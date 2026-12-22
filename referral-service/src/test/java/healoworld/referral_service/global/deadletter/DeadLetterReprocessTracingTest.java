package healoworld.referral_service.global.deadletter;

import healoworld.referral_service.domain.enums.Role;
import healoworld.referral_service.global.exception.BaseException;
import healoworld.referral_service.global.exception.ErrorCode;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.otel.bridge.OtelCurrentTraceContext;
import io.micrometer.tracing.otel.bridge.OtelTracer;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.LinkData;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * 관리자 재처리 span과 최초 장애 Span Link를 운영과 같은 OpenTelemetry 구현(OtelTracer 브리지 + SDK)으로 확인한다.
 * Kafka·DB는 mock이다. 실제 브로커·HTTP 요청에서의 trace 연결은 DeadLetterReprocessTracingIntegrationTest가 본다
 */
@ExtendWith(MockitoExtension.class)
class DeadLetterReprocessTracingTest {

    private static final UUID ADMIN_ID = UUID.randomUUID();
    private static final String ORIGINAL_TOPIC = "slot-results";
    private static final String STORED_TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String STORED_SPAN_ID = "00f067aa0ba902b7";
    private static final AttributeKey<String> TOPIC_TAG = AttributeKey.stringKey(DeadLetterReprocessTracing.ORIGINAL_TOPIC_TAG);

    @Mock
    private KafkaTemplate<String, String> kafkaTemplate;

    @Mock
    private DeadLetterEventRepository deadLetterEventRepository;

    private SdkTracerProvider tracerProvider;
    private InMemorySpanExporter spanExporter;
    private Tracer tracer;
    private DeadLetterReprocessTracing reprocessTracing;
    private DeadLetterService deadLetterService;

    @BeforeEach
    void setUp() {
        spanExporter = InMemorySpanExporter.create();
        tracerProvider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(spanExporter)).build();
        tracer = new OtelTracer(tracerProvider.get("test"), new OtelCurrentTraceContext(), event -> { });
        reprocessTracing = new DeadLetterReprocessTracing(provider(tracer));
        deadLetterService = new DeadLetterService(kafkaTemplate, deadLetterEventRepository, reprocessTracing);
    }

    @AfterEach
    void tearDown() {
        tracerProvider.close();
    }

    // ── 부모·Link ──

    @Test
    @DisplayName("재처리 span은 관리자 요청 span의 자식이고, 저장된 traceparent로 Link를 1개 건다. 최초 trace는 부모가 아니다")
    void reprocessSpanIsChildOfAdminSpanAndLinksStoredContext() {
        DeadLetterEvent event = pending("00-" + STORED_TRACE_ID + "-" + STORED_SPAN_ID + "-01");
        givenPendingAndPublishSucceeds(event);
        AtomicReference<Span> spanDuringSend = new AtomicReference<>();
        given(kafkaTemplate.send(any(ProducerRecord.class))).willAnswer(invocation -> {
            spanDuringSend.set(tracer.currentSpan());
            return success();
        });

        Span admin = tracer.nextSpan().name("http post /api/v1/referral-dead-letters/{deadLetterId}/reprocess").start();
        try (Tracer.SpanInScope ignored = tracer.withSpan(admin)) {
            DeadLetterDetailResponse response = deadLetterService.reprocess(ADMIN_ID, Role.ADMIN, event.getId());

            assertThat(response.status()).isEqualTo(DeadLetterStatus.REPROCESSED);
            // 재처리 span을 닫은 뒤 관리자 요청 span으로 돌아온다
            assertThat(tracer.currentSpan()).isEqualTo(admin);
        } finally {
            admin.end();
        }

        SpanData reprocess = reprocessSpan();
        assertThat(reprocess.getTraceId()).isEqualTo(admin.context().traceId()).isNotEqualTo(STORED_TRACE_ID);
        assertThat(reprocess.getParentSpanId()).isEqualTo(admin.context().spanId());
        assertThat(reprocess.hasEnded()).isTrue();
        assertThat(reprocess.getStatus().getStatusCode()).isEqualTo(StatusCode.UNSET);
        assertThat(reprocess.getLinks()).singleElement().satisfies(link -> assertLink(link, true));
        assertThat(reprocess.getAttributes().get(TOPIC_TAG)).isEqualTo(ORIGINAL_TOPIC);
        // 발행은 재처리 span 안에서 일어난다 → KafkaTemplate이 이 span을 부모로 발행 span을 만들고 traceparent를 싣는다
        assertThat(spanDuringSend.get().context().spanId()).isEqualTo(reprocess.getSpanId());
        // 과거 traceparent를 재발행 메시지에 넣지 않는다 (mock 템플릿이라 observation 헤더도 없다)
        assertThat(sentRecord().headers().headers("traceparent")).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"00, false", "01, true", "02, false", "03, true"})
    @DisplayName("Link의 sampled는 저장된 flags의 sampled 비트를 따른다 (샘플링 안 된 context도 유효하면 Link를 건다)")
    void linkKeepsSampledBit(String flags, boolean sampled) {
        DeadLetterEvent event = pending("00-" + STORED_TRACE_ID + "-" + STORED_SPAN_ID + "-" + flags);
        givenPendingAndPublishSucceeds(event);

        deadLetterService.reprocess(ADMIN_ID, Role.ADMIN, event.getId());

        assertThat(reprocessSpan().getLinks()).singleElement().satisfies(link -> assertLink(link, sampled));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"garbage", "00-00000000000000000000000000000000-00f067aa0ba902b7-01",
            "00-4BF92F3577B34DA6A3CE929D0E0E4736-00f067aa0ba902b7-01"})
    @DisplayName("저장된 context가 없거나(기존 데이터) 무효하면 Link 없이 재처리 span만 만들고 재처리는 정상 완료한다")
    void noLinkForMissingOrInvalidStoredContext(String stored) {
        DeadLetterEvent event = pending(stored);
        givenPendingAndPublishSucceeds(event);

        DeadLetterDetailResponse response = deadLetterService.reprocess(ADMIN_ID, Role.ADMIN, event.getId());

        assertThat(response.status()).isEqualTo(DeadLetterStatus.REPROCESSED);
        assertThat(reprocessSpan().getLinks()).isEmpty();
        verify(kafkaTemplate).send(any(ProducerRecord.class));
    }

    @Test
    @DisplayName("현재 span이 없으면 재처리 span이 새 trace의 루트가 되고, 저장된 trace를 부모로 삼지 않는다")
    void rootWhenNoCurrentSpan() {
        DeadLetterEvent event = pending("00-" + STORED_TRACE_ID + "-" + STORED_SPAN_ID + "-01");
        givenPendingAndPublishSucceeds(event);

        deadLetterService.reprocess(ADMIN_ID, Role.ADMIN, event.getId());

        SpanData reprocess = reprocessSpan();
        assertThat(reprocess.getParentSpanContext().isValid()).isFalse();
        assertThat(reprocess.getTraceId()).isNotEqualTo(STORED_TRACE_ID);
        assertThat(reprocess.getLinks()).hasSize(1);
    }

    @Test
    @DisplayName("이 서비스의 업무 토픽이 아니면 dead_letter.original_topic 속성을 기록하지 않는다")
    void topicTagOnlyForKnownTopics() {
        DeadLetterEvent event = DeadLetterEvent.create("unexpected-topic", 0, 1L, "k", "e", "t", "{}",
                "java.lang.IllegalArgumentException", "IllegalArgumentException", null);
        givenPendingAndPublishSucceeds(event);

        deadLetterService.reprocess(ADMIN_ID, Role.ADMIN, event.getId());

        assertThat(reprocessSpan().getAttributes().get(TOPIC_TAG)).isNull();
        assertThat(reprocessSpan().getAttributes().size()).isZero();
    }

    // ── 실패: span 종료·오류 기록·context 복원, 기존 예외·상태 유지 ──

    @Test
    @DisplayName("Kafka 발행 실패: 기존처럼 503 예외·PENDING 유지, 재처리 span은 ERROR로 끝나고 관리자 span으로 돌아온다")
    void publishFailure() {
        DeadLetterEvent event = pending("00-" + STORED_TRACE_ID + "-" + STORED_SPAN_ID + "-01");
        given(deadLetterEventRepository.findByIdForUpdate(event.getId())).willReturn(Optional.of(event));
        given(kafkaTemplate.send(any(ProducerRecord.class)))
                .willReturn(CompletableFuture.failedFuture(new IllegalStateException("broker down")));

        assertRepublishFailsInsideAdminSpan(event);

        SpanData reprocess = reprocessSpan();
        assertThat(reprocess.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
        assertThat(reprocess.getLinks()).hasSize(1);
    }

    @Test
    @DisplayName("Kafka 발행 타임아웃: 503 예외·PENDING 유지, 재처리 span ERROR·종료")
    @SuppressWarnings("unchecked")
    void publishTimeout() throws Exception {
        DeadLetterEvent event = pending(null);
        given(deadLetterEventRepository.findByIdForUpdate(event.getId())).willReturn(Optional.of(event));
        CompletableFuture<SendResult<String, String>> future = mock(CompletableFuture.class);
        given(future.get(anyLong(), eq(TimeUnit.SECONDS))).willThrow(new TimeoutException());
        given(kafkaTemplate.send(any(ProducerRecord.class))).willReturn(future);

        assertRepublishFailsInsideAdminSpan(event);

        assertThat(reprocessSpan().getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
    }

    @Test
    @DisplayName("대기 중 인터럽트: 503 예외와 함께 스레드 interrupt 상태가 유지되고, 재처리 span은 ERROR로 끝난다")
    @SuppressWarnings("unchecked")
    void interruptedWhileWaiting() throws Exception {
        DeadLetterEvent event = pending(null);
        given(deadLetterEventRepository.findByIdForUpdate(event.getId())).willReturn(Optional.of(event));
        CompletableFuture<SendResult<String, String>> future = mock(CompletableFuture.class);
        given(future.get(anyLong(), eq(TimeUnit.SECONDS))).willThrow(new InterruptedException());
        given(kafkaTemplate.send(any(ProducerRecord.class))).willReturn(future);

        try {
            assertRepublishFailsInsideAdminSpan(event);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();   // 다음 테스트에 남기지 않는다
        }
        assertThat(reprocessSpan().getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
    }

    // ── 허용되지 않은 재처리: span·발행 없음 ──

    @Test
    @DisplayName("ADMIN이 아니면 403, 저장소·Kafka를 건드리지 않고 재처리 span도 만들지 않는다")
    void nonAdmin() {
        assertErrorCode(() -> deadLetterService.reprocess(ADMIN_ID, Role.REQUESTER, UUID.randomUUID()), ErrorCode.ADMIN_ONLY);

        verifyNoInteractions(deadLetterEventRepository, kafkaTemplate);
        assertThat(spanExporter.getFinishedSpanItems()).isEmpty();
    }

    @Test
    @DisplayName("없는 메시지(404)·이미 처리된 메시지(409)는 발행하지 않고 재처리 span도 만들지 않는다")
    void notFoundOrAlreadyResolved() {
        UUID missing = UUID.randomUUID();
        given(deadLetterEventRepository.findByIdForUpdate(missing)).willReturn(Optional.empty());
        DeadLetterEvent resolved = pending("00-" + STORED_TRACE_ID + "-" + STORED_SPAN_ID + "-01");
        resolved.markIgnored(ADMIN_ID);
        given(deadLetterEventRepository.findByIdForUpdate(resolved.getId())).willReturn(Optional.of(resolved));

        assertErrorCode(() -> deadLetterService.reprocess(ADMIN_ID, Role.ADMIN, missing), ErrorCode.DEAD_LETTER_NOT_FOUND);
        assertErrorCode(() -> deadLetterService.reprocess(ADMIN_ID, Role.ADMIN, resolved.getId()),
                ErrorCode.DEAD_LETTER_ALREADY_RESOLVED);

        verifyNoInteractions(kafkaTemplate);
        assertThat(spanExporter.getFinishedSpanItems()).isEmpty();
    }

    // ── Tracer가 없거나 span을 만들 수 없어도 재처리는 그대로 ──

    @Test
    @DisplayName("Tracer 빈이 없으면 span 없이 재발행을 한 번만 하고 결과는 같다")
    void withoutTracer() {
        DeadLetterService service = new DeadLetterService(kafkaTemplate, deadLetterEventRepository,
                new DeadLetterReprocessTracing(new StaticListableBeanFactory().getBeanProvider(Tracer.class)));
        DeadLetterEvent event = pending("00-" + STORED_TRACE_ID + "-" + STORED_SPAN_ID + "-01");
        givenPendingAndPublishSucceeds(event);

        assertThat(service.reprocess(ADMIN_ID, Role.ADMIN, event.getId()).status()).isEqualTo(DeadLetterStatus.REPROCESSED);
        verify(kafkaTemplate).send(any(ProducerRecord.class));
        assertThat(spanExporter.getFinishedSpanItems()).isEmpty();
    }

    @Test
    @DisplayName("NOOP Tracer(추적 비활성화)여도 재처리는 정상 완료한다")
    void withNoopTracer() {
        DeadLetterService service = new DeadLetterService(kafkaTemplate, deadLetterEventRepository,
                new DeadLetterReprocessTracing(provider(Tracer.NOOP)));
        DeadLetterEvent event = pending("00-" + STORED_TRACE_ID + "-" + STORED_SPAN_ID + "-01");
        givenPendingAndPublishSucceeds(event);

        assertThat(service.reprocess(ADMIN_ID, Role.ADMIN, event.getId()).status()).isEqualTo(DeadLetterStatus.REPROCESSED);
        verify(kafkaTemplate).send(any(ProducerRecord.class));
    }

    @Test
    @DisplayName("span 생성이 실패해도 재발행은 정확히 한 번 실행되고 예외가 재처리로 번지지 않는다")
    void spanCreationFailureDoesNotBreakReprocess() {
        Tracer broken = mock(Tracer.class);
        given(broken.spanBuilder()).willThrow(new IllegalStateException("tracer broken"));
        DeadLetterReprocessTracing tracing = new DeadLetterReprocessTracing(provider(broken));
        AtomicInteger runs = new AtomicInteger();

        tracing.run(pending(null), runs::incrementAndGet);

        assertThat(runs).hasValue(1);
    }

    @Test
    @DisplayName("재발행이 Error를 던져도 span을 ERROR로 끝내고 같은 예외를 그대로 던진다")
    void errorIsRethrownAndSpanEnded() {
        AssertionError failure = new AssertionError("boom");

        assertThatThrownBy(() -> reprocessTracing.run(pending(null), () -> { throw failure; })).isSameAs(failure);

        assertThat(reprocessSpan().getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
        assertThat(tracer.currentSpan()).isNull();
        assertThat(Context.current()).isEqualTo(Context.root());
    }

    // ── helpers ──

    private void assertRepublishFailsInsideAdminSpan(DeadLetterEvent event) {
        Span admin = tracer.nextSpan().name("admin").start();
        try (Tracer.SpanInScope ignored = tracer.withSpan(admin)) {
            assertErrorCode(() -> deadLetterService.reprocess(ADMIN_ID, Role.ADMIN, event.getId()),
                    ErrorCode.DEAD_LETTER_REPUBLISH_FAILED);
            assertThat(tracer.currentSpan()).isEqualTo(admin);
        } finally {
            admin.end();
        }
        assertThat(event.getDeadLetterStatus()).isEqualTo(DeadLetterStatus.PENDING);
        assertThat(event.getResolvedBy()).isNull();
        assertThat(reprocessSpan().getParentSpanId()).isEqualTo(admin.context().spanId());
        assertThat(reprocessSpan().hasEnded()).isTrue();
    }

    private void givenPendingAndPublishSucceeds(DeadLetterEvent event) {
        given(deadLetterEventRepository.findByIdForUpdate(event.getId())).willReturn(Optional.of(event));
        org.mockito.Mockito.lenient().when(kafkaTemplate.send(any(ProducerRecord.class))).thenReturn(success());
    }

    private SpanData reprocessSpan() {
        List<SpanData> spans = spanExporter.getFinishedSpanItems().stream()
                .filter(span -> span.getName().equals(DeadLetterReprocessTracing.SPAN_NAME)).toList();
        assertThat(spans).as("재처리 span (재처리 1번에 1개)").hasSize(1);
        return spans.getFirst();
    }

    private static void assertLink(LinkData link, boolean sampled) {
        SpanContext context = link.getSpanContext();
        assertThat(context.getTraceId()).isEqualTo(STORED_TRACE_ID);
        assertThat(context.getSpanId()).isEqualTo(STORED_SPAN_ID);
        assertThat(context.isSampled()).isEqualTo(sampled);
        assertThat(link.getAttributes().isEmpty()).isTrue();
    }

    @SuppressWarnings("unchecked")
    private ProducerRecord<String, String> sentRecord() {
        ArgumentCaptor<ProducerRecord<String, String>> captor = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(kafkaTemplate).send(captor.capture());
        return captor.getValue();
    }

    private static DeadLetterEvent pending(String traceParent) {
        return DeadLetterEvent.create(ORIGINAL_TOPIC, 2, 100L, "reservation-1", UUID.randomUUID().toString(),
                "SlotHeld", "{}", "java.lang.IllegalArgumentException", "IllegalArgumentException", traceParent);
    }

    private static CompletableFuture<SendResult<String, String>> success() {
        return CompletableFuture.completedFuture(mock(SendResult.class));
    }

    private static org.springframework.beans.factory.ObjectProvider<Tracer> provider(Tracer tracer) {
        StaticListableBeanFactory beanFactory = new StaticListableBeanFactory();
        beanFactory.addBean("tracer", tracer);
        return beanFactory.getBeanProvider(Tracer.class);
    }

    private static void assertErrorCode(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, ErrorCode code) {
        assertThatThrownBy(call).isInstanceOfSatisfying(BaseException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo(code));
    }
}
