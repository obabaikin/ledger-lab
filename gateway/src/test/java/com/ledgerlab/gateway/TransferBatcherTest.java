package com.ledgerlab.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import com.ledgerlab.gateway.domain.Transfer;
import com.ledgerlab.gateway.domain.TransferStatus;
import com.ledgerlab.gateway.service.AcceptOutcome;
import com.ledgerlab.gateway.service.AcceptTimeoutException;
import com.ledgerlab.gateway.service.GatewayStoppingException;
import com.ledgerlab.gateway.service.IdempotencyConflictException;
import com.ledgerlab.gateway.service.TransferBatcher;
import com.ledgerlab.gateway.service.TransferRequest;
import com.ledgerlab.gateway.service.TransferService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.transaction.CannotCreateTransactionException;

class TransferBatcherTest {

    private static final long GATHER_MILLIS = 200L;
    private static final String DEADLOCK_DETECTED = "40P01";
    private static final String LOCK_NOT_AVAILABLE = "55P03";
    private static final Duration STOP_REACHES_THE_WRITER = Duration.ofSeconds(5);

    private final TransferService service = mock(TransferService.class);
    private final List<Integer> calls = new CopyOnWriteArrayList<>();
    private final CountDownLatch firstHeld = new CountDownLatch(1);
    private final CountDownLatch releaseFirst = new CountDownLatch(1);
    private final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private TransferBatcher batcher;

    @AfterEach
    void tearDown() throws InterruptedException {
        releaseFirst.countDown();
        batcher.stop();
        pool.shutdownNow();
    }

    private TransferBatcher batcher() {
        return batcher(Duration.ofSeconds(5));
    }

    private TransferBatcher batcher(Duration answerTimeout) {
        var props = TransferAdmissionTest.props(new GatewayProperties.Accept(10, 1, answerTimeout));
        batcher = new TransferBatcher(service, props, registry);
        batcher.start();
        return batcher;
    }

    private double countedAsStopping() {
        return registry.counter("gateway.transfers", "outcome", "stopping").count();
    }

    private static TransferRequest request() {
        return new TransferRequest(UUID.randomUUID(), 1, 2, 100);
    }

    private double joined() {
        return registry.counter(TransferBatcher.JOINED_METRIC).count();
    }

    /** As the controller submits: a repeat waits for the write of its first copy, otherwise it is accepted. */
    private Transfer submit(TransferRequest request) throws InterruptedException {
        var joined = batcher.joinWrite(request);
        return joined != null ? joined : batcher.accept(request);
    }

    private Future<Transfer> heldFirstCopy(TransferRequest request) throws InterruptedException {
        var first = pool.submit(() -> batcher.accept(request));
        firstHeld.await(5, TimeUnit.SECONDS);
        return first;
    }

    private static List<AcceptOutcome> allAccepted(List<TransferRequest> requests) {
        return requests.stream()
            .<AcceptOutcome>map(it -> new AcceptOutcome.Accepted(new Transfer(
                it.transferId(), it.fromAccount(), it.toAccount(), it.amountCents(), TransferStatus.ACCEPTED, null, Instant.now(), null)))
            .toList();
    }

    /** The first call holds the only writer, so the next requests gather into one batch behind it. */
    private void answering(Function<List<TransferRequest>, List<AcceptOutcome>> batch) {
        doAnswer(call -> {
            List<TransferRequest> requests = call.getArgument(0);
            calls.add(requests.size());
            if (calls.size() == 1) {
                firstHeld.countDown();
                releaseFirst.await();
            }
            return batch.apply(requests);
        }).when(service).acceptAll(anyList());
    }

    private List<Future<Transfer>> submitBehindFirst(int count) throws Exception {
        var first = pool.submit(() -> batcher.accept(request()));
        firstHeld.await(5, TimeUnit.SECONDS);
        var rest = new ArrayList<Future<Transfer>>();
        for (var i = 0; i < count; i++) {
            rest.add(pool.submit(() -> batcher.accept(request())));
        }
        Thread.sleep(GATHER_MILLIS);
        releaseFirst.countDown();
        first.get(5, TimeUnit.SECONDS);
        return rest;
    }

    @Test
    void a_batch_that_gets_no_connection_fails_as_a_whole_and_is_not_split_into_single_writes() throws Exception {
        answering(requests -> {
            if (requests.size() > 1) {
                throw new CannotCreateTransactionException("no connection");
            }
            return allAccepted(requests);
        });
        batcher();

        var gathered = submitBehindFirst(3);

        for (var future : gathered) {
            assertThatThrownBy(() -> future.get(5, TimeUnit.SECONDS)).hasCauseInstanceOf(CannotCreateTransactionException.class);
        }
        assertThat(calls).containsExactly(1, 3);
    }

    private static PessimisticLockingFailureException deadlock() {
        return new PessimisticLockingFailureException("lost a deadlock", new SQLException("deadlock detected", DEADLOCK_DETECTED));
    }

    @Test
    void a_batch_whose_first_write_lost_a_deadlock_is_written_once_more_and_all_its_requests_get_their_transfer() throws Exception {
        answering(requests -> {
            if (calls.size() == 2) {
                throw deadlock();
            }
            return allAccepted(requests);
        });
        batcher();

        var gathered = submitBehindFirst(3);

        for (var future : gathered) {
            assertThat(future.get(5, TimeUnit.SECONDS)).isNotNull();
        }
        assertThat(calls).containsExactly(1, 3, 3);
    }

    @Test
    void a_batch_that_loses_a_deadlock_twice_in_a_row_fails_for_all_its_requests_without_a_third_write() throws Exception {
        answering(requests -> {
            if (requests.size() > 1) {
                throw deadlock();
            }
            return allAccepted(requests);
        });
        batcher();

        var gathered = submitBehindFirst(3);

        for (var future : gathered) {
            assertThatThrownBy(() -> future.get(5, TimeUnit.SECONDS)).hasCauseInstanceOf(PessimisticLockingFailureException.class);
        }
        assertThat(calls).containsExactly(1, 3, 3);
    }

    @Test
    void a_batch_that_lost_a_deadlock_after_the_batcher_began_to_stop_is_not_written_again() throws Exception {
        var stops = new CopyOnWriteArrayList<Future<?>>();
        doAnswer(call -> {
            List<TransferRequest> requests = call.getArgument(0);
            calls.add(requests.size());
            stops.add(pool.submit(() -> {
                batcher.stop();
                return null;
            }));
            try {
                Thread.sleep(STOP_REACHES_THE_WRITER.toMillis());
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            }
            throw deadlock();
        }).when(service).acceptAll(anyList());
        batcher();

        assertThatThrownBy(() -> batcher.accept(request())).isInstanceOf(PessimisticLockingFailureException.class);
        stops.getFirst().get(5, TimeUnit.SECONDS);
        assertThat(calls).containsExactly(1);
    }

    @Test
    void a_batch_that_fails_on_a_lock_other_than_a_deadlock_is_not_written_again() throws Exception {
        answering(requests -> {
            if (requests.size() > 1) {
                throw new PessimisticLockingFailureException("lock timeout", new SQLException("lock not available", LOCK_NOT_AVAILABLE));
            }
            return allAccepted(requests);
        });
        batcher();

        var gathered = submitBehindFirst(3);

        for (var future : gathered) {
            assertThatThrownBy(() -> future.get(5, TimeUnit.SECONDS)).hasCauseInstanceOf(PessimisticLockingFailureException.class);
        }
        assertThat(calls).containsExactly(1, 3);
    }

    @Test
    void a_batch_whose_data_the_database_refuses_is_written_again_one_by_one() throws Exception {
        answering(requests -> {
            if (requests.size() > 1) {
                throw new DataIntegrityViolationException("bad row");
            }
            return allAccepted(requests);
        });
        batcher();

        var gathered = submitBehindFirst(3);

        for (var future : gathered) {
            assertThat(future.get(5, TimeUnit.SECONDS)).isNotNull();
        }
        assertThat(calls).containsExactly(1, 3, 1, 1, 1);
    }

    @Test
    @DisplayName("every batch write is timed, a failed one included")
    void every_batch_write_is_timed_a_failed_one_included() throws Exception {
        answering(requests -> {
            if (requests.size() > 1) {
                throw new CannotCreateTransactionException("no connection");
            }
            return allAccepted(requests);
        });
        batcher();

        var gathered = submitBehindFirst(3);
        for (var future : gathered) {
            assertThatThrownBy(() -> future.get(5, TimeUnit.SECONDS)).hasCauseInstanceOf(CannotCreateTransactionException.class);
        }

        assertThat(registry.timer(TransferBatcher.COMMIT_METRIC).count()).isEqualTo(2);
    }

    @Test
    void a_writer_outlives_an_error_of_its_batch_and_answers_the_next_one() throws Exception {
        answering(requests -> {
            if (requests.size() > 1) {
                throw new OutOfMemoryError("simulated");
            }
            return allAccepted(requests);
        });
        batcher();

        var gathered = submitBehindFirst(2);
        for (var future : gathered) {
            assertThatThrownBy(() -> future.get(5, TimeUnit.SECONDS)).hasCauseInstanceOf(OutOfMemoryError.class);
        }

        assertThat(batcher.accept(request())).isNotNull();
    }

    @Test
    @DisplayName("a request the writers do not answer in time gets a timeout, not an endless wait")
    void a_request_the_writers_do_not_answer_in_time_gets_a_timeout_not_an_endless_wait() throws Exception {
        answering(TransferBatcherTest::allAccepted);
        batcher(Duration.ofMillis(200));

        var held = pool.submit(() -> batcher.accept(request()));
        firstHeld.await(5, TimeUnit.SECONDS);

        assertThatThrownBy(() -> batcher.accept(request())).isInstanceOf(AcceptTimeoutException.class);
        held.cancel(true);
    }

    @Test
    void requests_still_in_the_queue_when_the_gateway_stops_are_answered_that_it_is_stopping() throws Exception {
        answering(TransferBatcherTest::allAccepted);
        batcher();
        var held = pool.submit(() -> batcher.accept(request()));
        firstHeld.await(5, TimeUnit.SECONDS);
        var queued = new ArrayList<Future<Transfer>>();
        for (var i = 0; i < 3; i++) {
            queued.add(pool.submit(() -> batcher.accept(request())));
        }
        Thread.sleep(GATHER_MILLIS);

        batcher.stop();

        for (var future : queued) {
            assertThatThrownBy(() -> future.get(1, TimeUnit.SECONDS)).hasCauseInstanceOf(GatewayStoppingException.class);
        }
        assertThat(countedAsStopping()).isEqualTo(queued.size());
        held.cancel(true);
    }

    @Test
    @DisplayName("a request arriving after the stop began is refused as stopping, not left to its timeout")
    void a_request_arriving_after_the_stop_began_is_refused_as_stopping_not_left_to_its_timeout() throws Exception {
        answering(TransferBatcherTest::allAccepted);
        batcher(Duration.ofMillis(500)).stop();

        assertThatThrownBy(() -> batcher.accept(request())).isInstanceOf(GatewayStoppingException.class);
        assertThat(calls).isEmpty();
        assertThat(countedAsStopping()).isEqualTo(1);
    }

    @Test
    @DisplayName("a repeat during the write of its first copy gets that copy's answer and is not written again")
    void a_repeat_during_the_write_of_its_first_copy_gets_that_copys_answer_and_is_not_written_again() throws Exception {
        answering(TransferBatcherTest::allAccepted);
        batcher();
        var request = request();
        var first = heldFirstCopy(request);

        var repeat = pool.submit(() -> submit(request));
        Thread.sleep(GATHER_MILLIS);
        releaseFirst.countDown();

        assertThat(repeat.get(5, TimeUnit.SECONDS)).isSameAs(first.get(5, TimeUnit.SECONDS));
        assertThat(calls).containsExactly(1);
        assertThat(joined()).isEqualTo(1);
    }

    @Test
    void a_repeat_with_a_different_body_during_the_write_of_its_first_copy_is_an_idempotency_conflict() throws Exception {
        answering(TransferBatcherTest::allAccepted);
        batcher();
        var request = request();
        var first = heldFirstCopy(request);

        var differentBody = new TransferRequest(request.transferId(), request.fromAccount(), request.toAccount(), request.amountCents() + 1);

        assertThatThrownBy(() -> submit(differentBody)).isInstanceOf(IdempotencyConflictException.class);
        assertThat(joined()).isZero();
        first.cancel(true);
    }

    @Test
    void a_repeat_whose_first_copy_failed_to_be_written_goes_the_usual_way_and_is_written() throws Exception {
        answering(requests -> {
            if (calls.size() == 1) {
                throw new CannotCreateTransactionException("no connection");
            }
            return allAccepted(requests);
        });
        batcher();
        var request = request();
        var first = heldFirstCopy(request);

        var repeat = pool.submit(() -> submit(request));
        Thread.sleep(GATHER_MILLIS);
        releaseFirst.countDown();

        assertThatThrownBy(() -> first.get(5, TimeUnit.SECONDS)).hasCauseInstanceOf(CannotCreateTransactionException.class);
        assertThat(repeat.get(5, TimeUnit.SECONDS).transferId()).isEqualTo(request.transferId());
        assertThat(calls).containsExactly(1, 1);
    }

    @Test
    void a_repeat_after_the_write_of_its_first_copy_finished_has_nothing_to_join() throws Exception {
        answering(TransferBatcherTest::allAccepted);
        batcher();
        var request = request();
        releaseFirst.countDown();
        batcher.accept(request);

        assertThat(batcher.joinWrite(request)).isNull();
        assertThat(joined()).isZero();
    }

    @Test
    @DisplayName("a repeat waits for the first copy's write within its own answer timeout counted from its arrival, not from the first copy's")
    void a_repeat_waits_within_its_own_answer_timeout_counted_from_its_arrival_not_from_the_first_copys() throws Exception {
        var answerTimeout = Duration.ofSeconds(1);
        var repeatArrivesAfter = Duration.ofMillis(600);
        answering(TransferBatcherTest::allAccepted);
        batcher(answerTimeout);
        var request = request();
        var first = heldFirstCopy(request);
        Thread.sleep(repeatArrivesAfter.toMillis());

        var repeat = pool.submit(() -> submit(request));
        // Past the first copy's timeout, well within the repeat's own.
        Thread.sleep(answerTimeout.minus(repeatArrivesAfter).plusMillis(GATHER_MILLIS).toMillis());
        releaseFirst.countDown();

        assertThatThrownBy(() -> first.get(5, TimeUnit.SECONDS)).hasCauseInstanceOf(AcceptTimeoutException.class);
        assertThat(repeat.get(5, TimeUnit.SECONDS).transferId()).isEqualTo(request.transferId());
        assertThat(calls).containsExactly(1);
    }

    @Test
    void a_repeat_whose_first_copy_is_not_written_within_the_answer_timeout_gets_an_accept_timeout() throws Exception {
        answering(TransferBatcherTest::allAccepted);
        batcher(Duration.ofMillis(200));
        var request = request();
        var first = heldFirstCopy(request);

        assertThatThrownBy(() -> submit(request)).isInstanceOf(AcceptTimeoutException.class);
        assertThatThrownBy(() -> first.get(5, TimeUnit.SECONDS)).hasCauseInstanceOf(AcceptTimeoutException.class);
        assertThat(joined()).isEqualTo(1);
    }
}
