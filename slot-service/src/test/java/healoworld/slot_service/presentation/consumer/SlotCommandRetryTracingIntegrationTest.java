package healoworld.slot_service.presentation.consumer;

import healoworld.slot_service.application.event.command.HoldRequestedEvent;
import healoworld.slot_service.application.service.SlotCommandHandler;
import healoworld.slot_service.domain.entity.Slot;
import healoworld.slot_service.domain.enums.SlotStatus;
import healoworld.slot_service.global.config.KafkaConfig;
import healoworld.slot_service.global.deadletter.DeadLetterEvent;
import healoworld.slot_service.global.deadletter.DeadLetterEventRepository;
import healoworld.slot_service.global.deadletter.DeadLetterStatus;
import healoworld.slot_service.global.metrics.SlotMetrics;
import healoworld.slot_service.infrastructure.repository.SlotRepository;
import healoworld.slot_service.support.FixedClockConfig;
import healoworld.slot_service.support.PostgresContainerSupport;
import healoworld.slot_service.support.fixture.SlotFixture;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.data.EventData;
import io.opentelemetry.sdk.trace.data.SpanData;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.kafka.KafkaContainer;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * slot-commands의 자동 재시도(DefaultErrorHandler)와 DLT 이동이 실제 @KafkaListener 경로에서 어떤 Trace를 남기는지 확인한다.
 * <p>
 * - 앱 전체 컨텍스트(운영 KafkaConfig 에러 핸들러·SlotCommandConsumer·DeadLetterConsumer)와 Testcontainers Kafka·Postgres를 쓴다.
 *   재시도 횟수·백오프는 운영 값 그대로다 (DB 일시 장애 소진 시나리오는 약 25초 걸린다)
 * - span은 운영과 같은 Boot OpenTelemetry 자동 구성(BatchSpanProcessor + SpanExportingPredicate)을 거쳐 메모리 exporter로 받는다.
 *   테스트 클래스패스에 spring-boot-micrometer-tracing-test가 없어 @SpringBootTest가 export·전파를 끄지 않는다 (smoke 테스트로 확인)
 * - 메시지마다 고유 traceparent를 실어 보내고 span을 그 traceId로만 고른다 (테스트 간 span 섞임 방지)
 * - 장애 주입 두 가지를 구분한다
 *   (a) SlotCommandHandler spy: 핸들러(트랜잭션) 진입 전에 실패 → DB 변경 없음
 *   (b) SlotMetrics spy: 트랜잭션 안에서 슬롯 UPDATE·이력·Outbox 기록 뒤 실패 → 롤백까지 확인
 */
@SpringBootTest(properties = {
        "spring.kafka.listener.auto-startup=true",
        "spring.kafka.consumer.group-id=" + SlotCommandRetryTracingIntegrationTest.GROUP_ID,
        "management.tracing.sampling.probability=1.0",
        // Boot는 이 값이 false면 OTLP뿐 아니라 W3C 전파기(TextMapPropagator)도 noop으로 바꾼다. 테스트 의도를 명시한다
        "management.tracing.export.enabled=true",
        "management.tracing.export.otlp.enabled=false"
})
@ActiveProfiles("test")
@Import({FixedClockConfig.class, SlotCommandRetryTracingIntegrationTest.TestConfig.class})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class SlotCommandRetryTracingIntegrationTest extends PostgresContainerSupport {

    static final String GROUP_ID = "slot-retry-tracing-test";
    private static final String TOPIC = "slot-commands";
    private static final String DLT = "slot-commands-dlt";
    private static final String DLT_GROUP_ID = "slot-service-dlt";
    private static final Duration WAIT = Duration.ofSeconds(60);
    // 백오프 간격 허용 오차: 하한은 설정값 그대로(잠들기는 설정보다 짧을 수 없다), 상한은 재poll·DB 처리 시간을 고려해 여유를 둔다
    private static final long GAP_LOWER_TOLERANCE_MS = 100;
    private static final long GAP_UPPER_TOLERANCE_MS = 3_000;

    private static final AttributeKey<String> EXCEPTION_TYPE = AttributeKey.stringKey("exception.type");
    private static final AttributeKey<String> OFFSET = AttributeKey.stringKey("messaging.kafka.message.offset");
    // docs/DISTRIBUTED_TRACING.md §9.2 TraceQL이 쓰는 속성: 소비 span은 source, 발행 span은 destination
    private static final AttributeKey<String> SOURCE_NAME = AttributeKey.stringKey("messaging.source.name");
    private static final AttributeKey<String> DESTINATION_NAME = AttributeKey.stringKey("messaging.destination.name");

    @ServiceConnection
    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:4.4.0");

    static {
        KAFKA.start();
    }

    @AfterAll
    static void stopKafka() {
        KAFKA.stop();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TestConfig {
        // 파티션 1개: 오프셋·커밋 검증을 단순하게 한다
        @Bean
        NewTopic slotCommands() {
            return TopicBuilder.name(TOPIC).partitions(1).replicas(1).build();
        }

        @Bean
        NewTopic slotCommandsDlt() {
            return TopicBuilder.name(DLT).partitions(1).replicas(1).build();
        }

        // Boot의 OpenTelemetry 자동 구성이 SpanExporter 빈을 모아 BatchSpanProcessor에 연결한다
        @Bean
        InMemorySpanExporter inMemorySpanExporter() {
            return InMemorySpanExporter.create();
        }
    }

    @Autowired private InMemorySpanExporter spanExporter;
    @Autowired private SlotRepository slotRepository;
    @Autowired private DeadLetterEventRepository deadLetterEventRepository;
    @Autowired private JdbcTemplate jdbcTemplate;
    @MockitoSpyBean private SlotCommandHandler slotCommandHandler;
    @MockitoSpyBean private SlotMetrics slotMetrics;

    private final List<String> sentTraceIds = new ArrayList<>();

    // 검증 증빙: 테스트가 보낸 메시지의 trace를 트리로 남긴다 (시각은 trace 첫 span 기준 ms, 부모 ID는 앞 8자리)
    @AfterEach
    void printTraceTrees(TestInfo testInfo) {
        StringBuilder out = new StringBuilder("\n[trace-tree] ").append(testInfo.getDisplayName()).append('\n');
        for (String traceId : sentTraceIds) {
            List<SpanData> spans = spansOf(traceId).stream().sorted(Comparator.comparingLong(SpanData::getStartEpochNanos)).toList();
            if (spans.isEmpty()) {
                continue;
            }
            long base = spans.getFirst().getStartEpochNanos();
            out.append("  trace=").append(traceId).append('\n');
            for (SpanData span : spans) {
                String exception = span.getEvents().stream().filter(e -> e.getName().equals("exception"))
                        .map(e -> e.getAttributes().get(EXCEPTION_TYPE)).findFirst().orElse("-");
                out.append(String.format("    %-26s %-8s span=%s parent=%s start=+%dms end=+%dms status=%s exception=%s offset=%s%n",
                        span.getName(), span.getKind(), span.getSpanId().substring(0, 8), span.getParentSpanId().substring(0, 8),
                        TimeUnit.NANOSECONDS.toMillis(span.getStartEpochNanos() - base),
                        TimeUnit.NANOSECONDS.toMillis(span.getEndEpochNanos() - base),
                        span.getStatus().getStatusCode(), exception, span.getAttributes().get(OFFSET)));
            }
        }
        System.out.print(out);
        sentTraceIds.clear();
    }

    // ------------------------------------------------------------------ 시나리오

    @Test
    @DisplayName("[smoke] @SpringBootTest에서 실제 Tracer·W3C 전파·SpanExporter가 동작해 헤더의 traceparent를 부모로 consumer span을 만든다")
    void tracingIsActiveInSpringBootTest() {
        Slot slot = slotRepository.save(SlotFixture.available());
        Sent sent = sendHold(slot.getId(), UUID.randomUUID());

        List<SpanData> attempts = awaitProcessSpans(sent, 1);

        assertThat(attempts.getFirst().getTraceId()).isEqualTo(sent.traceId);
        assertThat(attempts.getFirst().getParentSpanId()).isEqualTo(sent.parentSpanId);
        assertThat(attempts.getFirst().getKind()).isEqualTo(SpanKind.CONSUMER);
    }

    @Test
    @DisplayName("1. 최초 소비 성공: 시도 1번, process span 1개(UNSET), 부모는 발행 span. HOLD·이력·Outbox·소비 기록 1건, 오프셋 커밋")
    void firstAttemptSucceeds() {
        Slot slot = slotRepository.save(SlotFixture.available());
        UUID reservationId = UUID.randomUUID();
        Sent sent = sendHold(slot.getId(), reservationId);

        List<SpanData> attempts = awaitProcessSpans(sent, 1);
        awaitCommitted(GROUP_ID, TOPIC, sent.offset + 1);

        assertSiblingsOf(sent, attempts);
        assertThat(attempts.getFirst().getStatus().getStatusCode()).isEqualTo(StatusCode.UNSET);
        verify(slotCommandHandler, times(1)).handleHoldRequested(any());
        assertHeldOnce(slot.getId(), reservationId, sent.eventId);
        assertNoDltSpans(sent);
    }

    @Test
    @DisplayName("2. 일시 오류 1번 후 성공 (핸들러 진입 전 실패): 시도 2번, 형제 span ERROR→UNSET, 간격 ≥ 1초")
    void transientFailureOnceThenSucceeds() {
        doThrow(new IllegalStateException("가상 일시 오류")).doCallRealMethod()
                .when(slotCommandHandler).handleHoldRequested(any());
        Slot slot = slotRepository.save(SlotFixture.available());
        UUID reservationId = UUID.randomUUID();
        Sent sent = sendHold(slot.getId(), reservationId);

        List<SpanData> attempts = awaitProcessSpans(sent, 2);
        awaitCommitted(GROUP_ID, TOPIC, sent.offset + 1);

        assertSiblingsOf(sent, attempts);
        assertError(attempts.get(0), IllegalStateException.class);
        assertThat(attempts.get(1).getStatus().getStatusCode()).isEqualTo(StatusCode.UNSET);
        assertGaps(attempts, 1_000);
        verify(slotCommandHandler, times(2)).handleHoldRequested(any());
        assertHeldOnce(slot.getId(), reservationId, sent.eventId);
        assertNoDltSpans(sent);
    }

    @Test
    @DisplayName("3. DB 일시 장애 3번 후 성공 (트랜잭션 안 DB 변경 후 실패): 시도 4번, 간격 1·2·4초, 실패 시도의 변경은 롤백돼 결과는 1건")
    void transientDbFailureInsideTransactionRetriedThenSucceeds() {
        doThrow(new QueryTimeoutException("가상 DB 타임아웃"))
                .doThrow(new QueryTimeoutException("가상 DB 타임아웃"))
                .doThrow(new QueryTimeoutException("가상 DB 타임아웃"))
                .doCallRealMethod()
                .when(slotMetrics).hold(any());
        Slot slot = slotRepository.save(SlotFixture.available());
        UUID reservationId = UUID.randomUUID();
        Sent sent = sendHold(slot.getId(), reservationId);

        List<SpanData> attempts = awaitProcessSpans(sent, 4);
        awaitCommitted(GROUP_ID, TOPIC, sent.offset + 1);

        assertSiblingsOf(sent, attempts);
        for (int i = 0; i < 3; i++) {
            assertError(attempts.get(i), QueryTimeoutException.class);
        }
        assertThat(attempts.get(3).getStatus().getStatusCode()).isEqualTo(StatusCode.UNSET);
        assertGaps(attempts, 1_000, 2_000, 4_000);
        // 핸들러 본문(슬롯 UPDATE·이력·Outbox 기록)은 4번 실행됐지만 앞의 3번은 롤백돼 결과는 1건만 남는다
        verify(slotCommandHandler, times(4)).handleHoldRequested(any());
        verify(slotMetrics, times(4)).hold(any());
        assertHeldOnce(slot.getId(), reservationId, sent.eventId);
        assertNoDltSpans(sent);
    }

    @Test
    @DisplayName("4a. 재시도 소진 → DLT: 시도 4번(ERROR), DLT send의 부모는 4번째 시도, DLT process의 부모는 DLT send. DLT 저장 1건, 원본 오프셋 커밋")
    void retriesExhaustedThenDeadLettered() {
        doThrow(new IllegalStateException("가상 처리 실패")).when(slotCommandHandler).handleHoldRequested(any());
        Slot slot = slotRepository.save(SlotFixture.available());
        Sent sent = sendHold(slot.getId(), UUID.randomUUID());

        List<SpanData> attempts = awaitProcessSpans(sent, 4);
        DltSpans dlt = awaitDltSpans(sent);
        awaitCommitted(GROUP_ID, TOPIC, sent.offset + 1);

        assertSiblingsOf(sent, attempts);
        attempts.forEach(attempt -> assertError(attempt, IllegalStateException.class));
        assertGaps(attempts, 1_000, 1_000, 1_000);
        assertDltChain(attempts.getLast(), dlt);
        verify(slotCommandHandler, times(4)).handleHoldRequested(any());
        assertUntouched(slot.getId(), sent.eventId);
        assertDeadLetterSaved(sent, IllegalStateException.class);
    }

    @Test
    @DisplayName("4b. DB 일시 장애 소진 → DLT (트랜잭션 안 실패): 시도 6번, 간격 1·2·4·8·10초, 모든 변경 롤백, DLT 저장 1건")
    void transientDbFailureExhaustedThenDeadLettered() {
        doThrow(new QueryTimeoutException("가상 DB 타임아웃")).when(slotMetrics).hold(any());
        Slot slot = slotRepository.save(SlotFixture.available());
        Sent sent = sendHold(slot.getId(), UUID.randomUUID());

        List<SpanData> attempts = awaitProcessSpans(sent, 6);
        DltSpans dlt = awaitDltSpans(sent);
        awaitCommitted(GROUP_ID, TOPIC, sent.offset + 1);

        assertSiblingsOf(sent, attempts);
        attempts.forEach(attempt -> assertError(attempt, QueryTimeoutException.class));
        assertGaps(attempts, 1_000, 2_000, 4_000, 8_000, 10_000);
        assertDltChain(attempts.getLast(), dlt);
        verify(slotMetrics, times(6)).hold(any());
        assertUntouched(slot.getId(), sent.eventId);
        assertDeadLetterSaved(sent, QueryTimeoutException.class);
    }

    @Test
    @DisplayName("5a. 재시도 제외(필수 필드 누락, 실제 검증 로직): 시도 1번 ERROR 후 바로 DLT. 핸들러는 호출되지 않는다")
    void notRetryableValidationFailureGoesToDltImmediately() {
        Slot slot = slotRepository.save(SlotFixture.available());
        UUID eventId = UUID.randomUUID();
        // reservationId 누락 (가상 데이터)
        String payload = """
                {"eventId":"%s","eventType":"HoldRequested","occurredAt":"2026-10-30T10:00:00","slotId":"%s","reservationId":null}
                """.formatted(eventId, slot.getId()).strip();
        Sent sent = send(slot.getId().toString(), eventId, HoldRequestedEvent.TYPE, payload);

        List<SpanData> attempts = awaitProcessSpans(sent, 1);
        DltSpans dlt = awaitDltSpans(sent);
        awaitCommitted(GROUP_ID, TOPIC, sent.offset + 1);

        assertSiblingsOf(sent, attempts);
        assertError(attempts.getFirst(), IllegalArgumentException.class);
        assertDltChain(attempts.getFirst(), dlt);
        verify(slotCommandHandler, never()).handleHoldRequested(any());
        assertUntouched(slot.getId(), sent.eventId);
        assertDeadLetterSaved(sent, IllegalArgumentException.class);
    }

    // 민감 정보 회귀 검증용 가상 마커 (실제 환자 정보 아님)
    private static final String MARKER = "ITDA-VIRTUAL-MARKER-7f3c";

    @Test
    @DisplayName("5c. 민감 정보: 본문·이전 예외 헤더에 넣은 마커가 span 오류 정보·DLT 헤더·DLT 저장 요약에 남지 않는다. 저장된 payload에는 원본 그대로 남는다")
    void unvalidatedInputIsNotExposedInSpanOrDltHeaders() {
        Slot slot = slotRepository.save(SlotFixture.available());
        UUID eventId = UUID.randomUUID();
        // reservationId 누락 + 본문에 마커 (가상 데이터). 수정 전에는 본문 전체가 예외 메시지에 들어갔다
        String payload = """
                {"eventId":"%s","eventType":"HoldRequested","occurredAt":"2026-10-30T10:00:00","slotId":"%s","reservationId":null,"memo":"%s"}
                """.formatted(eventId, slot.getId(), MARKER).strip();
        Sent sent = send(slot.getId().toString(), eventId, HoldRequestedEvent.TYPE, payload, record -> {
            // 다른 경로에서 DLT를 거쳐 다시 들어온 메시지처럼 예외 헤더를 같은 이름으로 2번씩 싣는다
            for (int i = 0; i < 2; i++) {
                for (String name : List.of(KafkaHeaders.DLT_EXCEPTION_MESSAGE, KafkaHeaders.DLT_EXCEPTION_STACKTRACE,
                        KafkaHeaders.DLT_KEY_EXCEPTION_MESSAGE, KafkaHeaders.DLT_KEY_EXCEPTION_STACKTRACE,
                        KafkaConfig.FAILURE_SUMMARY_HEADER)) {
                    record.headers().add(name, (MARKER + " 이전 실패").getBytes(StandardCharsets.UTF_8));
                }
            }
        });

        List<SpanData> attempts = awaitProcessSpans(sent, 1);
        DltSpans dlt = awaitDltSpans(sent);
        awaitCommitted(GROUP_ID, TOPIC, sent.offset + 1);

        assertError(attempts.getFirst(), IllegalArgumentException.class);
        assertDltChain(attempts.getFirst(), dlt);
        // 앱이 만드는 span(시도·DLT send·DLT process)의 status description·속성·이벤트 속성에 마커가 없다
        for (SpanData span : spansOf(sent.traceId)) {
            assertThat(span.getStatus().getDescription()).as(span.getName() + " status").doesNotContain(MARKER);
            span.getAttributes().forEach((key, value) ->
                    assertThat(String.valueOf(value)).as(span.getName() + " " + key).doesNotContain(MARKER));
            span.getEvents().forEach(event -> event.getAttributes().forEach((key, value) ->
                    assertThat(String.valueOf(value)).as(span.getName() + " " + key).doesNotContain(MARKER)));
        }
        // DLT 저장: 실패 요약·예외 클래스에는 마커가 없고, payload는 재처리용 원본이라 마커가 그대로 있다
        DeadLetterEvent saved = assertDeadLetterSaved(sent, IllegalArgumentException.class);
        assertThat(saved.getFailureSummary()).isEqualTo("IllegalArgumentException");
        assertThat(saved.getPayload()).contains(MARKER);
        verify(slotCommandHandler, never()).handleHoldRequested(any());
        assertUntouched(slot.getId(), sent.eventId);
    }

    @Test
    @DisplayName("5b. 재시도 제외(JSON 파싱 오류): 시도 1번 ERROR(JacksonException 계열) 후 바로 DLT")
    void notRetryableJsonFailureGoesToDltImmediately() {
        UUID slotId = UUID.randomUUID();
        Sent sent = send(slotId.toString(), UUID.randomUUID(), HoldRequestedEvent.TYPE, "{not-json");

        List<SpanData> attempts = awaitProcessSpans(sent, 1);
        DltSpans dlt = awaitDltSpans(sent);
        awaitCommitted(GROUP_ID, TOPIC, sent.offset + 1);

        assertSiblingsOf(sent, attempts);
        assertThat(attempts.getFirst().getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
        assertThat(exceptionEvent(attempts.getFirst()).getAttributes().get(EXCEPTION_TYPE)).startsWith("tools.jackson.");
        assertDltChain(attempts.getFirst(), dlt);
        verify(slotCommandHandler, never()).handleHoldRequested(any());
        assertThat(deadLettersOf(sent.eventId)).hasSize(1);
    }

    @Test
    @DisplayName("6. DLT Consumer: 같은 DLT 레코드가 다시 와도 원본 위치(topic·partition·offset)로 중복을 걸러 1건만 저장하고, DLT 그룹 오프셋도 커밋한다")
    void deadLetterConsumerStoresOnceForDuplicateDelivery() {
        doThrow(new IllegalArgumentException("가상 형식 오류")).when(slotCommandHandler).handleHoldRequested(any());
        Slot slot = slotRepository.save(SlotFixture.available());
        Sent sent = sendHold(slot.getId(), UUID.randomUUID());
        DltSpans first = awaitDltSpans(sent);
        DeadLetterEvent saved = assertDeadLetterSaved(sent, IllegalArgumentException.class);

        // DeadLetterPublishingRecoverer가 붙이는 원본 위치 헤더를 그대로 담아 같은 DLT 레코드를 한 번 더 보낸다
        String dupTraceId = randomHex(32);
        String dupParent = randomHex(16);
        ProducerRecord<String, String> duplicate = new ProducerRecord<>(DLT, saved.getMessageKey(), saved.getPayload());
        duplicate.headers().add(KafkaHeaders.DLT_ORIGINAL_TOPIC, TOPIC.getBytes(StandardCharsets.UTF_8));
        duplicate.headers().add(KafkaHeaders.DLT_ORIGINAL_PARTITION, ByteBuffer.allocate(Integer.BYTES).putInt(0).array());
        duplicate.headers().add(KafkaHeaders.DLT_ORIGINAL_OFFSET, ByteBuffer.allocate(Long.BYTES).putLong(sent.offset).array());
        duplicate.headers().add("eventId", sent.eventId.toString().getBytes(StandardCharsets.UTF_8));
        duplicate.headers().add("traceparent", ("00-" + dupTraceId + "-" + dupParent + "-01").getBytes(StandardCharsets.UTF_8));
        sentTraceIds.add(dupTraceId);
        RecordMetadata dupMeta = produce(duplicate);

        await().atMost(WAIT).untilAsserted(() -> assertThat(spansOf(dupTraceId)).anySatisfy(span -> {
            assertThat(span.getName()).isEqualTo(DLT + " process");
            assertThat(span.getParentSpanId()).isEqualTo(dupParent);
            assertThat(span.getStatus().getStatusCode()).isEqualTo(StatusCode.UNSET);
        }));
        awaitCommitted(DLT_GROUP_ID, DLT, dupMeta.offset() + 1);
        assertThat(deadLettersOf(sent.eventId)).hasSize(1);
        assertThat(first.process.getStatus().getStatusCode()).isEqualTo(StatusCode.UNSET);
    }

    @Test
    @DisplayName("멱등성: 처리 완료된 eventId가 다시 오면 span은 새로 생기지만(UNSET) 상태·Outbox·소비 기록은 늘지 않는다")
    void duplicateCommandIsSkippedByInbox() {
        Slot slot = slotRepository.save(SlotFixture.available());
        UUID reservationId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        Sent first = sendHold(slot.getId(), reservationId, eventId);
        awaitProcessSpans(first, 1);
        awaitCommitted(GROUP_ID, TOPIC, first.offset + 1);

        Sent second = sendHold(slot.getId(), reservationId, eventId);
        List<SpanData> again = awaitProcessSpans(second, 1);
        awaitCommitted(GROUP_ID, TOPIC, second.offset + 1);

        assertThat(again.getFirst().getStatus().getStatusCode()).isEqualTo(StatusCode.UNSET);
        verify(slotCommandHandler, times(2)).handleHoldRequested(any());
        assertHeldOnce(slot.getId(), reservationId, eventId);
    }

    // ------------------------------------------------------------------ span 검증

    // 모든 시도가 같은 traceId·같은 부모(발행 span)를 가진 형제이고, 같은 오프셋을 가리키는지
    private void assertSiblingsOf(Sent sent, List<SpanData> attempts) {
        assertThat(attempts).allSatisfy(span -> {
            assertThat(span.getTraceId()).isEqualTo(sent.traceId);
            assertThat(span.getParentSpanId()).isEqualTo(sent.parentSpanId);
            assertThat(span.getKind()).isEqualTo(SpanKind.CONSUMER);
            assertThat(span.getAttributes().get(SOURCE_NAME)).isEqualTo(TOPIC);
            assertThat(span.getAttributes().get(OFFSET)).isEqualTo(String.valueOf(sent.offset));
        });
        assertThat(attempts).extracting(SpanData::getSpanId).doesNotHaveDuplicates();
    }

    private void assertError(SpanData span, Class<? extends Throwable> type) {
        assertThat(span.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
        assertThat(exceptionEvent(span).getAttributes().get(EXCEPTION_TYPE)).isEqualTo(type.getName());
    }

    private static EventData exceptionEvent(SpanData span) {
        return span.getEvents().stream().filter(e -> e.getName().equals("exception")).findFirst()
                .orElseThrow(() -> new AssertionError("exception 이벤트 없음: " + span));
    }

    // 앞 시도 span 종료 → 다음 시도 span 시작 사이 간격. 백오프 대기가 span 밖에 있으면 이 간격이 백오프 이상이다
    private void assertGaps(List<SpanData> attempts, long... expectedMillis) {
        assertThat(attempts).hasSize(expectedMillis.length + 1);
        for (int i = 0; i < expectedMillis.length; i++) {
            long gap = TimeUnit.NANOSECONDS.toMillis(attempts.get(i + 1).getStartEpochNanos() - attempts.get(i).getEndEpochNanos());
            assertThat(gap).as("시도 %d → %d 간격(ms)", i + 1, i + 2)
                    .isBetween(expectedMillis[i] - GAP_LOWER_TOLERANCE_MS, expectedMillis[i] + GAP_UPPER_TOLERANCE_MS);
        }
    }

    private void assertDltChain(SpanData lastAttempt, DltSpans dlt) {
        assertThat(dlt.send.getKind()).isEqualTo(SpanKind.PRODUCER);
        assertThat(dlt.send.getAttributes().get(DESTINATION_NAME)).isEqualTo(DLT);
        assertThat(dlt.send.getParentSpanId()).isEqualTo(lastAttempt.getSpanId());
        assertThat(dlt.process.getKind()).isEqualTo(SpanKind.CONSUMER);
        assertThat(dlt.process.getAttributes().get(SOURCE_NAME)).isEqualTo(DLT);
        assertThat(dlt.process.getParentSpanId()).isEqualTo(dlt.send.getSpanId());
        assertThat(dlt.process.getStatus().getStatusCode()).isEqualTo(StatusCode.UNSET);
    }

    private void assertNoDltSpans(Sent sent) {
        assertThat(spansOf(sent.traceId)).noneMatch(span -> span.getName().startsWith(DLT));
    }

    private List<SpanData> awaitProcessSpans(Sent sent, int expected) {
        await().atMost(WAIT).until(() -> processSpans(sent).size() >= expected);
        List<SpanData> spans = processSpans(sent);
        assertThat(spans).as("시도 span 수").hasSize(expected);
        return spans;
    }

    private List<SpanData> processSpans(Sent sent) {
        return spansOf(sent.traceId).stream()
                .filter(span -> span.getName().equals(TOPIC + " process"))
                .sorted(Comparator.comparingLong(SpanData::getStartEpochNanos))
                .toList();
    }

    private DltSpans awaitDltSpans(Sent sent) {
        await().atMost(WAIT).until(() -> spanNamed(sent, DLT + " send") != null && spanNamed(sent, DLT + " process") != null);
        assertThat(spansOf(sent.traceId).stream().filter(span -> span.getName().startsWith(DLT))).hasSize(2);
        return new DltSpans(spanNamed(sent, DLT + " send"), spanNamed(sent, DLT + " process"));
    }

    private SpanData spanNamed(Sent sent, String name) {
        return spansOf(sent.traceId).stream().filter(span -> span.getName().equals(name)).findFirst().orElse(null);
    }

    private List<SpanData> spansOf(String traceId) {
        return spanExporter.getFinishedSpanItems().stream().filter(span -> span.getTraceId().equals(traceId)).toList();
    }

    // ------------------------------------------------------------------ 데이터 검증

    private void assertHeldOnce(UUID slotId, UUID reservationId, UUID eventId) {
        Slot slot = slotRepository.findById(slotId).orElseThrow();
        assertThat(slot.getStatus()).isEqualTo(SlotStatus.HELD);
        assertThat(slot.getReservationId()).isEqualTo(reservationId);
        assertThat(count("select count(*) from p_slot_status_histories where slot_id = ?", slotId)).isEqualTo(1);
        assertThat(count("select count(*) from p_outbox_events where aggregate_id = ?", slotId)).isEqualTo(1);
        assertThat(count("select count(*) from p_consumed_events where id = ?", eventId)).isEqualTo(1);
        assertThat(deadLettersOf(eventId)).isEmpty();
    }

    private void assertUntouched(UUID slotId, UUID eventId) {
        Slot slot = slotRepository.findById(slotId).orElseThrow();
        assertThat(slot.getStatus()).isEqualTo(SlotStatus.AVAILABLE);
        assertThat(slot.getReservationId()).isNull();
        assertThat(count("select count(*) from p_slot_status_histories where slot_id = ?", slotId)).isZero();
        assertThat(count("select count(*) from p_outbox_events where aggregate_id = ?", slotId)).isZero();
        assertThat(count("select count(*) from p_consumed_events where id = ?", eventId)).isZero();
    }

    private DeadLetterEvent assertDeadLetterSaved(Sent sent, Class<? extends Throwable> cause) {
        await().atMost(WAIT).until(() -> !deadLettersOf(sent.eventId).isEmpty());
        List<DeadLetterEvent> saved = deadLettersOf(sent.eventId);
        assertThat(saved).hasSize(1);
        DeadLetterEvent event = saved.getFirst();
        assertThat(event.getOriginalTopic()).isEqualTo(TOPIC);
        assertThat(event.getOriginalPartition()).isZero();
        assertThat(event.getOriginalOffset()).isEqualTo(sent.offset);
        assertThat(event.getDeadLetterStatus()).isEqualTo(DeadLetterStatus.PENDING);
        assertThat(event.getExceptionClass()).isEqualTo(cause.getName());
        return event;
    }

    private List<DeadLetterEvent> deadLettersOf(UUID eventId) {
        return deadLetterEventRepository.findAll().stream()
                .filter(event -> eventId.toString().equals(event.getEventId()))
                .toList();
    }

    private long count(String sql, Object arg) {
        Long value = jdbcTemplate.queryForObject(sql, Long.class, arg);
        return value == null ? 0 : value;
    }

    // ACK: 성공하거나 DLT로 넘긴 뒤 컨테이너가 다음 오프셋을 커밋해야 한다 (재시작 시 같은 메시지를 다시 처리하지 않는다)
    private void awaitCommitted(String groupId, String topic, long expectedOffset) {
        await().atMost(WAIT).untilAsserted(() -> assertThat(committedOffset(groupId, topic)).isEqualTo(expectedOffset));
    }

    private static long committedOffset(String groupId, String topic) throws Exception {
        try (Admin admin = Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers()))) {
            Map<TopicPartition, OffsetAndMetadata> offsets = admin.listConsumerGroupOffsets(groupId)
                    .partitionsToOffsetAndMetadata().get(10, TimeUnit.SECONDS);
            OffsetAndMetadata committed = offsets.get(new TopicPartition(topic, 0));
            return committed == null ? -1 : committed.offset();
        }
    }

    // ------------------------------------------------------------------ 발행

    private Sent sendHold(UUID slotId, UUID reservationId) {
        return sendHold(slotId, reservationId, UUID.randomUUID());
    }

    private Sent sendHold(UUID slotId, UUID reservationId, UUID eventId) {
        String payload = """
                {"eventId":"%s","eventType":"HoldRequested","occurredAt":"2026-10-30T10:00:00","slotId":"%s","reservationId":"%s"}
                """.formatted(eventId, slotId, reservationId).strip();
        return send(slotId.toString(), eventId, HoldRequestedEvent.TYPE, payload);
    }

    // referral의 발행 span을 흉내 낸 고유 traceparent를 싣는다. 이 traceId로만 span을 골라 테스트끼리 섞이지 않게 한다
    private Sent send(String key, UUID eventId, String eventType, String payload) {
        return send(key, eventId, eventType, payload, record -> { });
    }

    private Sent send(String key, UUID eventId, String eventType, String payload,
                      java.util.function.Consumer<ProducerRecord<String, String>> customizer) {
        String traceId = randomHex(32);
        String parentSpanId = randomHex(16);
        sentTraceIds.add(traceId);
        ProducerRecord<String, String> record = new ProducerRecord<>(TOPIC, key, payload);
        record.headers().add("eventId", eventId.toString().getBytes(StandardCharsets.UTF_8));
        record.headers().add("eventType", eventType.getBytes(StandardCharsets.UTF_8));
        record.headers().add("traceparent", ("00-" + traceId + "-" + parentSpanId + "-01").getBytes(StandardCharsets.UTF_8));
        customizer.accept(record);
        RecordMetadata metadata = produce(record);
        return new Sent(traceId, parentSpanId, eventId, metadata.offset());
    }

    private static RecordMetadata produce(ProducerRecord<String, String> record) {
        try (KafkaProducer<String, String> producer = new KafkaProducer<>(Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class))) {
            return producer.send(record).get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String randomHex(int length) {
        return (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", "").substring(0, length);
    }

    private record Sent(String traceId, String parentSpanId, UUID eventId, long offset) {
    }

    private record DltSpans(SpanData send, SpanData process) {
    }
}
