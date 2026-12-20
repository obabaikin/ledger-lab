package com.ledgerlab.gateway.service;

import com.ledgerlab.gateway.GatewayProperties;
import com.ledgerlab.gateway.domain.Transfer;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.lang.reflect.UndeclaredThrowableException;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.stream.IntStream;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;

/** Each writer takes what gathered while its last batch committed: a lone request goes at once. */
@Component
public class TransferBatcher {

    public static final String WRITER_THREAD = "accept-writer-";
    public static final String COMMIT_METRIC = "gateway.accept.commit";
    public static final String JOINED_METRIC = "gateway.accept.joined";
    private static final Duration STOP_WAIT = Duration.ofSeconds(5);
    private static final double[] BATCH_PERCENTILES = {0.5, 0.99};
    private static final Duration SHORTEST_COMMIT = Duration.ofMillis(1);
    private static final Duration LONGEST_COMMIT = Duration.ofSeconds(60);
    private static final String DEADLOCK_DETECTED = "40P01";

    private static final Logger log = LoggerFactory.getLogger(TransferBatcher.class);

    private final Function<List<TransferRequest>, List<AcceptOutcome>> writeBatch;
    private final LinkedBlockingQueue<Pending> queue = new LinkedBlockingQueue<>();
    private final ConcurrentHashMap<UUID, Pending> inProgress = new ConcurrentHashMap<>();
    private final int maxBatch;
    private final Duration answerTimeout;
    private final DistributionSummary batchSizes;
    private final Timer commits;
    private final Counter refusedAsStopping;
    private final Counter joined;
    private final List<Thread> writers;

    private volatile boolean stopping = false;

    private record Pending(TransferRequest request, CompletableFuture<Transfer> result) {
        Pending(TransferRequest request) {
            this(request, new CompletableFuture<>());
        }
    }

    public TransferBatcher(
        Function<List<TransferRequest>, List<AcceptOutcome>> writeBatch,
        GatewayProperties props,
        MeterRegistry registry
    ) {
        this.writeBatch = writeBatch;
        this.maxBatch = props.accept().batchSize();
        this.answerTimeout = props.accept().answerTimeout();
        this.batchSizes = DistributionSummary.builder("gateway.accept.batch.size")
            .description("submissions committed in one transaction")
            .publishPercentiles(BATCH_PERCENTILES)
            .register(registry);
        this.commits = Timer.builder(COMMIT_METRIC)
            .description("time of one write to the database, from its start to the commit or the failure; a batch whose data was refused adds one per row written again, one that lost a deadlock one more")
            .publishPercentileHistogram()
            .minimumExpectedValue(SHORTEST_COMMIT)
            .maximumExpectedValue(LONGEST_COMMIT)
            .register(registry);
        this.refusedAsStopping = Counter.builder("gateway.transfers").tag("outcome", "stopping").register(registry);
        this.joined = Counter.builder(JOINED_METRIC)
            .description("repeats that waited for the write of their first copy instead of being written again")
            .register(registry);
        this.writers = IntStream.range(0, props.accept().writers())
            .mapToObj(index -> Thread.ofPlatform().name(WRITER_THREAD + index).daemon().unstarted(this::write))
            .toList();
    }

    @Autowired
    public TransferBatcher(TransferService service, GatewayProperties props, MeterRegistry registry) {
        this(service::acceptAll, props, registry);
    }

    @PostConstruct
    public void start() {
        writers.forEach(Thread::start);
    }

    @PreDestroy
    public void stop() throws InterruptedException {
        stopping = true;
        writers.forEach(Thread::interrupt);
        for (var writer : writers) {
            writer.join(STOP_WAIT.toMillis());
        }
        for (var pending = queue.poll(); pending != null; pending = queue.poll()) {
            pending.result().completeExceptionally(refusedAsStopping());
        }
    }

    /**
     * A repeat of a submission this instance is writing waits for that write instead of taking a place of its own.
     *
     * @return the first copy's transfer, or null when there is no write to wait for or it failed: then accept it as usual
     */
    public @Nullable Transfer joinWrite(TransferRequest request) throws InterruptedException {
        var pending = inProgress.get(request.transferId());
        if (pending == null) {
            return null;
        }
        if (!pending.request().equals(request)) {
            throw new IdempotencyConflictException(request.transferId());
        }
        joined.increment();
        try {
            return pending.result().get(answerTimeout.toNanos(), TimeUnit.NANOSECONDS);
        } catch (ExecutionException e) {
            return null;
        } catch (TimeoutException e) {
            throw new AcceptTimeoutException(request.transferId(), answerTimeout);
        }
    }

    public Transfer accept(TransferRequest request) throws InterruptedException {
        var pending = new Pending(request);
        track(pending);
        queue.put(pending);
        // After the put, not before: a stop that emptied the queue just before it would leave this request to its timeout.
        if (stopping && queue.remove(pending)) {
            var refused = refusedAsStopping();
            pending.result().completeExceptionally(refused);
            throw refused;
        }
        try {
            return pending.result().get(answerTimeout.toNanos(), TimeUnit.NANOSECONDS);
        } catch (ExecutionException e) {
            switch (e.getCause()) {
                case RuntimeException cause -> throw cause;
                case Error cause -> throw cause;
                case InterruptedException cause -> throw cause;
                case null, default -> throw new UndeclaredThrowableException(e.getCause());
            }
        } catch (TimeoutException e) {
            throw new AcceptTimeoutException(request.transferId(), answerTimeout);
        } finally {
            // The writer may wake this thread before its own removal runs: a repeat after this answer takes the usual way.
            if (pending.result().isDone()) {
                inProgress.remove(request.transferId(), pending);
            }
        }
    }

    // The latest copy replaces a failed one whose entry is not removed yet, so later repeats wait for this write.
    @SuppressWarnings("FutureReturnValueIgnored") // the removal throws nothing that could go unseen
    private void track(Pending pending) {
        var transferId = pending.request().transferId();
        inProgress.put(transferId, pending);
        pending.result().whenComplete((transfer, failure) -> inProgress.remove(transferId, pending));
    }

    private GatewayStoppingException refusedAsStopping() {
        refusedAsStopping.increment();
        return new GatewayStoppingException();
    }

    private void write() {
        var batch = new ArrayList<Pending>(maxBatch);
        while (true) {
            try {
                batch.add(queue.take());
            } catch (InterruptedException e) {
                return;
            }
            queue.drainTo(batch, maxBatch - 1);
            batchSizes.record(batch.size());
            try {
                write(batch);
            } catch (Throwable e) {
                // A writer that dies leaves its requests and every later one of its queue waiting: answer and go on.
                batch.forEach(it -> it.result().completeExceptionally(e));
                if (e instanceof InterruptedException) {
                    return;
                }
            } finally {
                batch.clear();
            }
        }
    }

    // Refused data is written again one by one, so that request fails alone; any other failure fails the whole batch,
    // as one by one would only multiply it.
    private void write(List<Pending> batch) {
        List<AcceptOutcome> outcomes;
        try {
            outcomes = writeOnceMoreOnDeadlock(batch);
        } catch (DataIntegrityViolationException e) {
            if (batch.size() == 1) {
                batch.getFirst().result().completeExceptionally(e);
            } else {
                log.warn("The database refused the data of a batch of {} transfers; writing them one by one", batch.size(), e);
                batch.forEach(it -> write(List.of(it)));
            }
            return;
        }
        for (var i = 0; i < Math.min(batch.size(), outcomes.size()); i++) {
            var result = batch.get(i).result();
            switch (outcomes.get(i)) {
                case AcceptOutcome.Accepted(var transfer) -> result.complete(transfer);
                case AcceptOutcome.Refused(var cause) -> result.completeExceptionally(cause);
            }
        }
    }

    // A batch at the edge of the idempotency window can lose a deadlock to another one (ADR 0026); written again, it
    // finds the winner's keys committed. Only once: a second deadlock in a row fails the batch.
    private List<AcceptOutcome> writeOnceMoreOnDeadlock(List<Pending> batch) {
        try {
            return timedWrite(batch);
        } catch (DataAccessException e) {
            if (stopping || !isDeadlock(e)) {
                throw e;
            }
            log.warn("A batch of {} transfers lost a deadlock in the database; writing it once more", batch.size(), e);
            return timedWrite(batch);
        }
    }

    private static boolean isDeadlock(Throwable failure) {
        for (var cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql && DEADLOCK_DETECTED.equals(sql.getSQLState())) {
                return true;
            }
        }
        return false;
    }

    private List<AcceptOutcome> timedWrite(List<Pending> batch) {
        var started = Timer.start();
        try {
            return writeBatch.apply(batch.stream().map(Pending::request).toList());
        } finally {
            started.stop(commits);
        }
    }
}
