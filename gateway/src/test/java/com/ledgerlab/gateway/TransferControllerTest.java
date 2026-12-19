package com.ledgerlab.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.ledgerlab.gateway.api.ApiVersioning;
import com.ledgerlab.gateway.api.GatewayErrors;
import com.ledgerlab.gateway.api.TransferController;
import com.ledgerlab.gateway.domain.Transfer;
import com.ledgerlab.gateway.domain.TransferStatus;
import com.ledgerlab.gateway.service.AcceptOutcome;
import com.ledgerlab.gateway.service.RecordedResultReader;
import com.ledgerlab.gateway.service.ResultWaiters;
import com.ledgerlab.gateway.service.TransferAdmission;
import com.ledgerlab.gateway.service.TransferBatcher;
import com.ledgerlab.gateway.service.TransferRequest;
import com.ledgerlab.gateway.service.TransferService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.accept.ApiVersionStrategy;
import org.springframework.web.servlet.config.annotation.ApiVersionConfigurer;

/** The controller over a real batcher and admission whose only writer holds the first write until released. */
@ExtendWith(OutputCaptureExtension.class)
class TransferControllerTest {

    private static final String TRANSFERS_PATH = "/" + ApiVersioning.PATH_VERSION + "/transfers";
    private static final String TIMEOUT_LOG = "No answer from the writers";
    private static final long GATHER_MILLIS = 200L;

    private final CountDownLatch firstHeld = new CountDownLatch(1);
    private final CountDownLatch releaseFirst = new CountDownLatch(1);
    private final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private TransferBatcher batcher;
    private MockMvc mvc;

    @AfterEach
    void tearDown() throws InterruptedException {
        releaseFirst.countDown();
        batcher.stop();
        pool.shutdownNow();
    }

    /** Room for every open submission, a single admission permit. */
    private void gateway(Duration answerTimeout) {
        var base = TransferAdmissionTest.props(new GatewayProperties.Accept(10, 1, answerTimeout));
        var props = new GatewayProperties(
            base.transfersTopic(), base.resultsTopic(), base.outbox(), base.consumer(), base.maxWait(), base.waitRead(), base.retryAfter(),
            base.closeLockTimeout(), new GatewayProperties.Inflight(10), base.admission(), base.accept(), base.warmUp(), base.periods(),
            base.latency());
        batcher = new TransferBatcher(this::heldFirstWrite, props, registry);
        batcher.start();
        var controller = new TransferController(
            mock(TransferService.class), batcher, mock(ResultWaiters.class), mock(RecordedResultReader.class),
            new TransferAdmission(props, registry), props, registry);
        mvc = MockMvcBuilders.standaloneSetup(controller).setApiVersionStrategy(versionStrategy()).build();
    }

    private static ApiVersionStrategy versionStrategy() {
        var configurer = new ApiVersionConfigurer() {
            ApiVersionStrategy strategy() {
                return getApiVersionStrategy();
            }
        };
        new ApiVersioning().configureApiVersioning(configurer);
        return configurer.strategy();
    }

    private List<AcceptOutcome> heldFirstWrite(List<TransferRequest> requests) {
        if (firstHeld.getCount() > 0) {
            firstHeld.countDown();
            try {
                releaseFirst.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
        return requests.stream()
            .<AcceptOutcome>map(it -> new AcceptOutcome.Accepted(new Transfer(
                it.transferId(), it.fromAccount(), it.toAccount(), it.amountCents(), TransferStatus.ACCEPTED, null, Instant.now(), null)))
            .toList();
    }

    private MvcResult submit(UUID transferId) throws Exception {
        return mvc.perform(post(TRANSFERS_PATH)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"transferId\":\"%s\",\"fromAccount\":1,\"toAccount\":2,\"amountCents\":100}".formatted(transferId)))
            .andReturn();
    }

    private Future<MvcResult> heldFirstCopy(UUID transferId) throws InterruptedException {
        var first = pool.submit(() -> submit(transferId));
        firstHeld.await(5, TimeUnit.SECONDS);
        return first;
    }

    private double joined() {
        return registry.counter(TransferBatcher.JOINED_METRIC).count();
    }

    @Test
    @DisplayName("a repeat during the write of its first copy gets its answer while the admission is full, not 503")
    void a_repeat_during_the_write_of_its_first_copy_gets_its_answer_while_the_admission_is_full_not_503() throws Exception {
        gateway(Duration.ofSeconds(5));
        var transferId = UUID.randomUUID();
        var first = heldFirstCopy(transferId);

        var repeat = pool.submit(() -> submit(transferId));
        Thread.sleep(GATHER_MILLIS);
        releaseFirst.countDown();

        assertThat(first.get(5, TimeUnit.SECONDS).getResponse().getStatus()).isEqualTo(HttpStatus.ACCEPTED.value());
        var repeated = repeat.get(5, TimeUnit.SECONDS).getResponse();
        assertThat(repeated.getStatus()).isEqualTo(HttpStatus.ACCEPTED.value());
        assertThat(repeated.getContentAsString()).contains(transferId.toString());
        assertThat(joined()).isEqualTo(1);
    }

    @Test
    @DisplayName("a repeat whose first copy is not written within its answer timeout is answered 504 accept-timeout")
    void a_repeat_whose_first_copy_is_not_written_within_its_answer_timeout_is_answered_504_accept_timeout() throws Exception {
        gateway(Duration.ofMillis(300));
        var transferId = UUID.randomUUID();
        var first = heldFirstCopy(transferId);

        var repeated = submit(transferId).getResponse();

        assertThat(first.get(5, TimeUnit.SECONDS).getResponse().getStatus()).isEqualTo(HttpStatus.GATEWAY_TIMEOUT.value());
        assertThat(repeated.getStatus()).isEqualTo(HttpStatus.GATEWAY_TIMEOUT.value());
        assertThat(repeated.getContentAsString()).contains(GatewayErrors.ACCEPT_TIMEOUT);
        assertThat(joined()).isEqualTo(1);
    }

    @Test
    @DisplayName("an accept timeout is answered 504 with error accept-timeout and logged as one WARN line without a stack")
    void an_accept_timeout_is_answered_504_with_error_accept_timeout_and_logged_as_one_WARN_line_without_a_stack(CapturedOutput output)
        throws Exception {
        gateway(Duration.ofMillis(300));
        var transferId = UUID.randomUUID();

        var answer = submit(transferId).getResponse();

        assertThat(answer.getStatus()).isEqualTo(HttpStatus.GATEWAY_TIMEOUT.value());
        assertThat(answer.getContentAsString()).isEqualTo("{\"error\":\"" + GatewayErrors.ACCEPT_TIMEOUT + "\"}");
        assertThat(output.getAll().lines().filter(line -> line.contains("WARN") && line.contains(TIMEOUT_LOG)))
            .singleElement().satisfies(line -> assertThat(line).contains(transferId.toString()));
        assertThat(output.getAll()).doesNotContain("\tat " + TransferBatcher.class.getName());
    }
}
