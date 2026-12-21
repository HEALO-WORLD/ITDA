package healoworld.slot_service.global.deadletter;

import healoworld.slot_service.application.event.command.HoldRequestedEvent;
import healoworld.slot_service.application.service.SlotCommandHandler;
import healoworld.slot_service.domain.entity.Slot;
import healoworld.slot_service.domain.enums.SlotStatus;
import healoworld.slot_service.infrastructure.repository.SlotRepository;
import healoworld.slot_service.support.FixedClockConfig;
import healoworld.slot_service.support.PostgresContainerSupport;
import healoworld.slot_service.support.fixture.SlotFixture;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.data.LinkData;
import io.opentelemetry.sdk.trace.data.SpanData;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.kafka.KafkaContainer;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;

/**
 * 실패 메시지 재처리가 원본 실패 trace와 Span Link로 이어지는지 실제 경로로 확인한다.
 * <p>
 * - 앱 전체 컨텍스트(운영 KafkaConfig 에러 핸들러·SlotCommandConsumer·DeadLetterConsumer·관리자 API)와 Testcontainers Kafka·Postgres를 쓴다
 * - 관리자 재처리는 실제 HTTP 요청(RANDOM_PORT)으로 부른다. 서버 span(관리자 API)이 재처리 span의 부모인지 보기 위해서다
 * - 실패 주입은 SlotCommandHandler spy(IllegalArgumentException = 재시도 없이 바로 DLT)로 한다
 * - span은 운영과 같은 Boot OpenTelemetry 자동 구성을 거쳐 메모리 exporter로 받는다
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.kafka.listener.auto-startup=true",
        "spring.kafka.consumer.group-id=" + DeadLetterReprocessTracingIntegrationTest.GROUP_ID,
        "management.tracing.sampling.probability=1.0",
        "management.tracing.export.enabled=true",
        "management.tracing.export.otlp.enabled=false"
})
@ActiveProfiles("test")
@Import({FixedClockConfig.class, DeadLetterReprocessTracingIntegrationTest.TestConfig.class})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class DeadLetterReprocessTracingIntegrationTest extends PostgresContainerSupport {

    static final String GROUP_ID = "slot-dlt-reprocess-tracing-test";
    private static final String TOPIC = "slot-commands";
    private static final String DLT = "slot-commands-dlt";
    private static final String REPROCESS_SPAN = DeadLetterReprocessTracing.SPAN_NAME;
    private static final String SERVER_SPAN = "http post /api/v1/slot-dead-letters/{deadLetterId}/reprocess";
    private static final Duration WAIT = Duration.ofSeconds(60);
    private static final AttributeKey<String> TOPIC_TAG = AttributeKey.stringKey(DeadLetterReprocessTracing.ORIGINAL_TOPIC_TAG);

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
        @Bean
        NewTopic slotCommands() {
            return TopicBuilder.name(TOPIC).partitions(1).replicas(1).build();
        }

        @Bean
        NewTopic slotCommandsDlt() {
            return TopicBuilder.name(DLT).partitions(1).replicas(1).build();
        }

        @Bean
        InMemorySpanExporter inMemorySpanExporter() {
            return InMemorySpanExporter.create();
        }
    }

    @LocalServerPort private int port;
    @Autowired private InMemorySpanExporter spanExporter;
    @Autowired private SlotRepository slotRepository;
    @Autowired private DeadLetterEventRepository deadLetterEventRepository;
    @MockitoSpyBean private SlotCommandHandler slotCommandHandler;
    // Boot 자동 구성 빈의 선언 타입이 KafkaTemplate<?, ?>라 raw 타입으로 감싼다
    @SuppressWarnings("rawtypes")
    @MockitoSpyBean private KafkaTemplate kafkaTemplate;

    private final HttpClient http = HttpClient.newHttpClient();
    private final List<String> traceIds = new ArrayList<>();
    // 직접 저장하는 행의 원본 오프셋: 실제 소비 오프셋(0부터)과 겹치지 않게 큰 값에서 시작한다 (uk_dead_letter_original)
    private static final java.util.concurrent.atomic.AtomicLong legacyOffset = new java.util.concurrent.atomic.AtomicLong(1_000_000L);

    @AfterEach
    void printTraceTrees(TestInfo testInfo) {
        StringBuilder out = new StringBuilder("\n[trace-tree] ").append(testInfo.getDisplayName()).append('\n');
        for (String traceId : traceIds) {
            List<SpanData> spans = spansOf(traceId).stream().sorted(Comparator.comparingLong(SpanData::getStartEpochNanos)).toList();
            out.append("  trace=").append(traceId).append('\n');
            for (SpanData span : spans) {
                out.append(String.format("    %-62s %-8s span=%s parent=%s status=%s links=%s%n",
                        span.getName(), span.getKind(), span.getSpanId(), span.getParentSpanId(), span.getStatus().getStatusCode(),
                        span.getLinks().stream().map(l -> l.getSpanContext().getTraceId() + "/" + l.getSpanContext().getSpanId()
                                + "(sampled=" + l.getSpanContext().isSampled() + ")").toList()));
            }
        }
        System.out.print(out);
        traceIds.clear();
        reset(slotCommandHandler, kafkaTemplate);
    }

    // ------------------------------------------------------------------ 시나리오

    @Test
    @DisplayName("1. 최초 실패 → DLT 저장 → 관리자 재처리 성공: DB trace_parent = DLT send span, 재처리 span은 관리자 API의 자식이고 원본 DLT send span을 Link한다. 재발행·재소비는 재처리 trace에 붙는다")
    void reprocessLinksToOriginalFailure() throws Exception {
        Slot slot = slotRepository.save(SlotFixture.available());
        UUID reservationId = UUID.randomUUID();
        doThrow(new IllegalArgumentException("가상 형식 오류")).doCallRealMethod()
                .when(slotCommandHandler).handleHoldRequested(any());
        Sent sent = sendHold(slot.getId(), reservationId);

        // 최초 실패와 DLT 저장
        DeadLetterEvent saved = awaitDeadLetter(sent.eventId, 1).getFirst();
        SpanData dltSend = awaitSpan(sent.traceId, DLT + " send");
        assertThat(saved.getTraceParent()).isEqualTo("00-" + sent.traceId + "-" + dltSend.getSpanId() + "-" + flags(dltSend));
        assertThat(saved.getTraceParent()).hasSize(DeadLetterTraceParent.LENGTH);

        // 관리자 재처리 (실제 HTTP)
        String adminTraceId = randomHex(32);
        String adminClientSpanId = randomHex(16);
        HttpResponse<String> response = reprocess(saved.getId(), "ADMIN", adminTraceId, adminClientSpanId);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).doesNotContain(sent.traceId).doesNotContain("traceparent");
        assertThat(deadLetterEventRepository.findById(saved.getId()).orElseThrow().getDeadLetterStatus())
                .isEqualTo(DeadLetterStatus.REPROCESSED);

        // 재처리 trace 구조: 관리자 서버 span → dead-letter reprocess(Link) → slot-commands send → slot-commands process
        SpanData server = awaitSpan(adminTraceId, SERVER_SPAN);
        SpanData reprocessSpan = awaitSpan(adminTraceId, REPROCESS_SPAN);
        SpanData republish = awaitSpan(adminTraceId, TOPIC + " send");
        SpanData reconsume = awaitSpan(adminTraceId, TOPIC + " process");

        assertThat(adminTraceId).isNotEqualTo(sent.traceId);
        assertThat(server.getKind()).isEqualTo(SpanKind.SERVER);
        assertThat(server.getParentSpanId()).isEqualTo(adminClientSpanId);
        assertThat(reprocessSpan.getParentSpanId()).isEqualTo(server.getSpanId());
        assertThat(reprocessSpan.getKind()).isEqualTo(SpanKind.INTERNAL);
        assertThat(reprocessSpan.getStatus().getStatusCode()).isEqualTo(StatusCode.UNSET);
        assertThat(reprocessSpan.getAttributes().get(TOPIC_TAG)).isEqualTo(TOPIC);
        assertThat(reprocessSpan.getAttributes().size()).isEqualTo(1);
        assertLinkedTo(reprocessSpan, sent.traceId, dltSend.getSpanId());
        assertThat(republish.getParentSpanId()).isEqualTo(reprocessSpan.getSpanId());
        assertThat(reconsume.getParentSpanId()).isEqualTo(republish.getSpanId());
        assertThat(reconsume.getStatus().getStatusCode()).isEqualTo(StatusCode.UNSET);

        // 원본 trace에는 재처리 span이 섞이지 않는다 (부모로 쓰지 않음)
        assertThat(spansOf(sent.traceId)).noneMatch(span -> span.getName().equals(REPROCESS_SPAN));

        // 재소비 성공: 슬롯 HOLD
        await().atMost(WAIT).until(() -> slotRepository.findById(slot.getId()).orElseThrow().getStatus() == SlotStatus.HELD);
    }

    @Test
    @DisplayName("2. 재처리 후 다시 실패 → 재-DLT: 새 DLT 행의 trace_parent는 직전 재처리 trace의 DLT send span을 가리킨다 (체인)")
    void reDeadLetterPointsToPreviousReprocessTrace() throws Exception {
        Slot slot = slotRepository.save(SlotFixture.available());
        doThrow(new IllegalArgumentException("가상 형식 오류")).when(slotCommandHandler).handleHoldRequested(any());
        Sent sent = sendHold(slot.getId(), UUID.randomUUID());
        DeadLetterEvent first = awaitDeadLetter(sent.eventId, 1).getFirst();

        String adminTraceId = randomHex(32);
        assertThat(reprocess(first.getId(), "ADMIN", adminTraceId, randomHex(16)).statusCode()).isEqualTo(200);

        List<DeadLetterEvent> rows = awaitDeadLetter(sent.eventId, 2);
        DeadLetterEvent second = rows.stream().filter(row -> !row.getId().equals(first.getId())).findFirst().orElseThrow();
        SpanData reprocessSpan = awaitSpan(adminTraceId, REPROCESS_SPAN);
        SpanData reDltSend = awaitSpan(adminTraceId, DLT + " send");
        SpanData failed = awaitSpan(adminTraceId, TOPIC + " process");

        assertThat(second.getDeadLetterStatus()).isEqualTo(DeadLetterStatus.PENDING);
        assertThat(second.getTraceParent()).isEqualTo("00-" + adminTraceId + "-" + reDltSend.getSpanId() + "-" + flags(reDltSend));
        assertThat(failed.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
        assertThat(reDltSend.getParentSpanId()).isEqualTo(failed.getSpanId());
        assertThat(deadLetterEventRepository.findById(first.getId()).orElseThrow().getDeadLetterStatus())
                .isEqualTo(DeadLetterStatus.REPROCESSED);

        // 두 번째 재처리는 직전 재처리 trace를 Link한다
        String secondAdminTraceId = randomHex(32);
        assertThat(reprocess(second.getId(), "ADMIN", secondAdminTraceId, randomHex(16)).statusCode()).isEqualTo(200);
        assertLinkedTo(awaitSpan(secondAdminTraceId, REPROCESS_SPAN), adminTraceId, reDltSend.getSpanId());
        assertLinkedTo(reprocessSpan, sent.traceId, awaitSpan(sent.traceId, DLT + " send").getSpanId());
    }

    @Test
    @DisplayName("3. trace_parent가 없는 기존 행(null)과 잘못된 값이 저장된 행도 Link 없이 정상 재처리된다")
    void legacyRowsReprocessWithoutLink() throws Exception {
        for (String stored : new String[]{null, "00-not-a-valid-traceparent"}) {
            Slot slot = slotRepository.save(SlotFixture.available());
            UUID eventId = UUID.randomUUID();
            DeadLetterEvent legacy = deadLetterEventRepository.save(DeadLetterEvent.create(TOPIC, 0, legacyOffset.incrementAndGet(),
                    slot.getId().toString(), eventId.toString(), HoldRequestedEvent.TYPE, holdPayload(eventId, slot.getId(), UUID.randomUUID()),
                    "java.lang.IllegalArgumentException", "IllegalArgumentException", stored));

            String adminTraceId = randomHex(32);
            assertThat(reprocess(legacy.getId(), "ADMIN", adminTraceId, randomHex(16)).statusCode()).isEqualTo(200);

            SpanData reprocessSpan = awaitSpan(adminTraceId, REPROCESS_SPAN);
            assertThat(reprocessSpan.getLinks()).isEmpty();
            assertThat(reprocessSpan.getParentSpanId()).isEqualTo(awaitSpan(adminTraceId, SERVER_SPAN).getSpanId());
            assertThat(awaitSpan(adminTraceId, TOPIC + " send").getParentSpanId()).isEqualTo(reprocessSpan.getSpanId());
            assertThat(deadLetterEventRepository.findById(legacy.getId()).orElseThrow().getDeadLetterStatus())
                    .isEqualTo(DeadLetterStatus.REPROCESSED);
            await().atMost(WAIT).until(() -> slotRepository.findById(slot.getId()).orElseThrow().getStatus() == SlotStatus.HELD);
        }
    }

    @Test
    @DisplayName("4. 재발행 실패: 503, PENDING 유지, 재처리 span은 ERROR로 끝나고 Link는 남는다")
    @SuppressWarnings("unchecked")
    void publishFailureKeepsPending() throws Exception {
        Slot slot = slotRepository.save(SlotFixture.available());
        doThrow(new IllegalArgumentException("가상 형식 오류")).when(slotCommandHandler).handleHoldRequested(any());
        Sent sent = sendHold(slot.getId(), UUID.randomUUID());
        DeadLetterEvent saved = awaitDeadLetter(sent.eventId, 1).getFirst();
        SpanData dltSend = awaitSpan(sent.traceId, DLT + " send");

        // 원본 토픽으로의 재발행만 실패시킨다 (DLT 발행 등 다른 발행은 그대로)
        doReturn(CompletableFuture.failedFuture(new KafkaException("가상 브로커 장애")))
                .when(kafkaTemplate).send(argThat((ProducerRecord<String, String> record) -> record != null && TOPIC.equals(record.topic())));

        String adminTraceId = randomHex(32);
        HttpResponse<String> response = reprocess(saved.getId(), "ADMIN", adminTraceId, randomHex(16));

        assertThat(response.statusCode()).isEqualTo(503);
        assertThat(response.body()).doesNotContain("가상 브로커 장애");
        assertThat(deadLetterEventRepository.findById(saved.getId()).orElseThrow().getDeadLetterStatus())
                .isEqualTo(DeadLetterStatus.PENDING);
        SpanData reprocessSpan = awaitSpan(adminTraceId, REPROCESS_SPAN);
        assertThat(reprocessSpan.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
        assertThat(reprocessSpan.getParentSpanId()).isEqualTo(awaitSpan(adminTraceId, SERVER_SPAN).getSpanId());
        assertLinkedTo(reprocessSpan, sent.traceId, dltSend.getSpanId());
    }

    @Test
    @DisplayName("5. 관리자가 아니면 403: 재처리 span·재발행 없음, PENDING 유지")
    @SuppressWarnings("unchecked")
    void nonAdminCreatesNoReprocessSpan() throws Exception {
        Slot slot = slotRepository.save(SlotFixture.available());
        doThrow(new IllegalArgumentException("가상 형식 오류")).when(slotCommandHandler).handleHoldRequested(any());
        Sent sent = sendHold(slot.getId(), UUID.randomUUID());
        DeadLetterEvent saved = awaitDeadLetter(sent.eventId, 1).getFirst();
        reset(kafkaTemplate);

        String adminTraceId = randomHex(32);
        assertThat(reprocess(saved.getId(), "REQUESTER", adminTraceId, randomHex(16)).statusCode()).isEqualTo(403);

        awaitSpan(adminTraceId, SERVER_SPAN);
        assertThat(spansOf(adminTraceId)).noneMatch(span -> span.getName().equals(REPROCESS_SPAN));
        verify(kafkaTemplate, never()).send(argThat((ProducerRecord<String, String> record) -> record != null && TOPIC.equals(record.topic())));
        assertThat(deadLetterEventRepository.findById(saved.getId()).orElseThrow().getDeadLetterStatus())
                .isEqualTo(DeadLetterStatus.PENDING);
    }

    @Test
    @DisplayName("6. 없는 ID 404, 이미 처리된 행 409: 재처리 span 없음")
    void notFoundAndConflictCreateNoReprocessSpan() throws Exception {
        String notFoundTrace = randomHex(32);
        assertThat(reprocess(UUID.randomUUID(), "ADMIN", notFoundTrace, randomHex(16)).statusCode()).isEqualTo(404);

        Slot slot = slotRepository.save(SlotFixture.available());
        UUID eventId = UUID.randomUUID();
        DeadLetterEvent done = DeadLetterEvent.create(TOPIC, 0, legacyOffset.incrementAndGet(), slot.getId().toString(),
                eventId.toString(), HoldRequestedEvent.TYPE, holdPayload(eventId, slot.getId(), UUID.randomUUID()),
                "java.lang.IllegalArgumentException", "IllegalArgumentException", null);
        done.markIgnored(UUID.randomUUID());
        done = deadLetterEventRepository.save(done);
        String conflictTrace = randomHex(32);
        assertThat(reprocess(done.getId(), "ADMIN", conflictTrace, randomHex(16)).statusCode()).isEqualTo(409);

        for (String traceId : List.of(notFoundTrace, conflictTrace)) {
            awaitSpan(traceId, SERVER_SPAN);
            assertThat(spansOf(traceId)).noneMatch(span -> span.getName().equals(REPROCESS_SPAN));
        }
    }

    // ------------------------------------------------------------------ 검증 도구

    private static void assertLinkedTo(SpanData span, String traceId, String spanId) {
        assertThat(span.getLinks()).hasSize(1);
        LinkData link = span.getLinks().getFirst();
        assertThat(link.getSpanContext().getTraceId()).isEqualTo(traceId);
        assertThat(link.getSpanContext().getSpanId()).isEqualTo(spanId);
        assertThat(link.getSpanContext().isSampled()).isTrue();
        assertThat(link.getSpanContext().isRemote()).isFalse();
        assertThat(link.getAttributes().isEmpty()).isTrue();
    }

    private static String flags(SpanData span) {
        return span.getSpanContext().getTraceFlags().asHex();
    }

    private SpanData awaitSpan(String traceId, String name) {
        await().atMost(WAIT).until(() -> spansOf(traceId).stream().anyMatch(span -> span.getName().equals(name)));
        List<SpanData> found = spansOf(traceId).stream().filter(span -> span.getName().equals(name)).toList();
        assertThat(found).as(name).hasSize(1);
        return found.getFirst();
    }

    private List<SpanData> spansOf(String traceId) {
        return spanExporter.getFinishedSpanItems().stream().filter(span -> span.getTraceId().equals(traceId)).toList();
    }

    private List<DeadLetterEvent> awaitDeadLetter(UUID eventId, int expected) {
        await().atMost(WAIT).until(() -> deadLettersOf(eventId).size() >= expected);
        List<DeadLetterEvent> rows = deadLettersOf(eventId);
        assertThat(rows).hasSize(expected);
        return rows;
    }

    private List<DeadLetterEvent> deadLettersOf(UUID eventId) {
        return deadLetterEventRepository.findAll().stream()
                .filter(event -> eventId.toString().equals(event.getEventId()))
                .toList();
    }

    // ------------------------------------------------------------------ 요청·발행

    // Gateway가 채우는 X-User-Id·X-Role을 직접 싣는다. traceparent는 관리자 요청 trace를 고르기 위한 가상 값이다
    private HttpResponse<String> reprocess(UUID deadLetterId, String role, String traceId, String parentSpanId) throws Exception {
        traceIds.add(traceId);
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/slot-dead-letters/" + deadLetterId + "/reprocess"))
                .header("X-User-Id", UUID.randomUUID().toString())
                .header("X-Role", role)
                .header("traceparent", "00-" + traceId + "-" + parentSpanId + "-01")
                .POST(HttpRequest.BodyPublishers.noBody())
                .timeout(Duration.ofSeconds(30))
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private Sent sendHold(UUID slotId, UUID reservationId) {
        UUID eventId = UUID.randomUUID();
        String traceId = randomHex(32);
        traceIds.add(traceId);
        ProducerRecord<String, String> record = new ProducerRecord<>(TOPIC, slotId.toString(), holdPayload(eventId, slotId, reservationId));
        record.headers().add("eventId", eventId.toString().getBytes(StandardCharsets.UTF_8));
        record.headers().add("eventType", HoldRequestedEvent.TYPE.getBytes(StandardCharsets.UTF_8));
        record.headers().add("traceparent", ("00-" + traceId + "-" + randomHex(16) + "-01").getBytes(StandardCharsets.UTF_8));
        produce(record);
        return new Sent(traceId, eventId);
    }

    private static String holdPayload(UUID eventId, UUID slotId, UUID reservationId) {
        return """
                {"eventId":"%s","eventType":"HoldRequested","occurredAt":"2026-10-30T10:00:00","slotId":"%s","reservationId":"%s"}
                """.formatted(eventId, slotId, reservationId).strip();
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

    private record Sent(String traceId, UUID eventId) {
    }
}
