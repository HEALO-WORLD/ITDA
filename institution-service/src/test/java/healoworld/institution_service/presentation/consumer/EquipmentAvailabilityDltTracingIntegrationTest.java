package healoworld.institution_service.presentation.consumer;

import healoworld.institution_service.application.event.EquipmentAvailabilityChangedEvent;
import healoworld.institution_service.application.service.equipment.EquipmentAvailabilityService;
import healoworld.institution_service.support.PostgresContainerSupport;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.data.EventData;
import io.opentelemetry.sdk.trace.data.SpanData;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.kafka.KafkaContainer;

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
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * equipment-availability 소비에서 재시도 제외 예외(IllegalArgumentException)가 나면 재시도 없이 DLT로 발행되고,
 * 그 DLT 발행 span이 실패한 소비 span에 이어지는지 실제 @KafkaListener 경로로 확인한다.
 * <p>
 * - institution-service에는 DLT Consumer가 없으므로 DLT process span·DLT 저장은 검증 대상이 아니다 (DLT send까지만)
 * - 장애는 mock 없이 실제 계약 검증 로직으로 낸다. 서비스(EquipmentAvailabilityService)는 spy로 호출 여부만 본다
 * - 가상 데이터만 쓴다
 */
@SpringBootTest(properties = {
        "spring.kafka.listener.auto-startup=true",
        "spring.kafka.consumer.group-id=" + EquipmentAvailabilityDltTracingIntegrationTest.GROUP_ID,
        "management.tracing.sampling.probability=1.0",
        // Boot는 이 값이 false면 OTLP뿐 아니라 W3C 전파기(TextMapPropagator)도 noop으로 바꾼다. 테스트 의도를 명시한다
        "management.tracing.export.enabled=true",
        "management.tracing.export.otlp.enabled=false"
})
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class EquipmentAvailabilityDltTracingIntegrationTest extends PostgresContainerSupport {

    static final String GROUP_ID = "institution-dlt-tracing-test";
    private static final String TOPIC = EquipmentAvailabilityChangedEvent.TOPIC;
    private static final String DLT = TOPIC + "-dlt";
    private static final Duration WAIT = Duration.ofSeconds(60);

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
        @Bean
        NewTopic equipmentAvailability() {
            return TopicBuilder.name(TOPIC).partitions(1).replicas(1).build();
        }

        @Bean
        NewTopic equipmentAvailabilityDlt() {
            return TopicBuilder.name(DLT).partitions(1).replicas(1).build();
        }

        @Bean
        InMemorySpanExporter inMemorySpanExporter() {
            return InMemorySpanExporter.create();
        }
    }

    @Autowired private InMemorySpanExporter spanExporter;
    @MockitoSpyBean private EquipmentAvailabilityService equipmentAvailabilityService;

    private final List<String> sentTraceIds = new ArrayList<>();

    @Test
    @DisplayName("계약 위반(헤더 eventId 불일치): 시도 1번 ERROR(IllegalArgumentException) 후 바로 DLT send. DLT send의 부모는 실패한 소비 span, 오프셋 커밋")
    void contractViolationGoesToDltImmediately() {
        UUID equipmentId = UUID.randomUUID();
        // 본문과 다른 eventId를 헤더에 싣는다 (계약 위반)
        Sent sent = send(equipmentId, UUID.randomUUID(), payload(UUID.randomUUID(), equipmentId, "MAINTENANCE"));

        SpanData attempt = awaitSingleAttempt(sent);
        SpanData dltSend = awaitDltSend(sent);
        awaitCommitted(sent.offset + 1);

        assertError(attempt, IllegalArgumentException.class);
        assertThat(dltSend.getKind()).isEqualTo(SpanKind.PRODUCER);
        assertThat(dltSend.getAttributes().get(DESTINATION_NAME)).isEqualTo(DLT);
        assertThat(dltSend.getParentSpanId()).isEqualTo(attempt.getSpanId());
        // DLT Consumer가 없으므로 DLT 소비 span은 생기지 않는다
        assertThat(spansOf(sent.traceId)).noneMatch(span -> span.getName().equals(DLT + " process"));
        verify(equipmentAvailabilityService, never()).apply(any());

        ConsumerRecord<String, String> dltRecord = readDlt(sent.eventId);
        assertThat(header(dltRecord, KafkaHeaders.DLT_ORIGINAL_TOPIC)).isEqualTo(TOPIC);
        assertThat(header(dltRecord, KafkaHeaders.DLT_EXCEPTION_FQCN)).isNotNull();
    }

    // 민감 정보 회귀 검증용 가상 마커 (실제 환자 정보 아님)
    private static final String MARKER = "ITDA-VIRTUAL-MARKER-7f3c";

    @Test
    @DisplayName("민감 정보: 검증 전 입력(status)과 원본의 이전 예외 헤더에 넣은 마커가 span 오류 정보·DLT 헤더에 남지 않는다. DLT payload에는 원본 그대로 남는다")
    void unvalidatedInputIsNotExposedInSpanOrDltHeaders() {
        UUID equipmentId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        // 계약 검증은 통과하고 상태 값만 알 수 없는 값 → 상태 값 검사에서 IllegalArgumentException
        Sent sent = send(equipmentId, eventId, payload(eventId, equipmentId, "UNKNOWN-" + MARKER), record -> {
            // 다른 경로에서 DLT를 거쳐 다시 들어온 메시지처럼 예외 헤더를 같은 이름으로 2번씩 싣는다
            for (int i = 0; i < 2; i++) {
                for (String name : List.of(KafkaHeaders.DLT_EXCEPTION_MESSAGE, KafkaHeaders.DLT_EXCEPTION_STACKTRACE,
                        KafkaHeaders.DLT_KEY_EXCEPTION_MESSAGE, KafkaHeaders.DLT_KEY_EXCEPTION_STACKTRACE)) {
                    record.headers().add(name, (MARKER + " 이전 실패").getBytes(StandardCharsets.UTF_8));
                }
            }
        });

        SpanData attempt = awaitSingleAttempt(sent);
        awaitDltSend(sent);
        awaitCommitted(sent.offset + 1);

        assertError(attempt, IllegalArgumentException.class);
        verify(equipmentAvailabilityService, never()).apply(any());
        // 앱이 만드는 span 오류 정보(status description·exception 이벤트 속성)에 입력값이 없다
        for (SpanData span : spansOf(sent.traceId)) {
            assertThat(span.getStatus().getDescription()).as(span.getName() + " status").doesNotContain(MARKER);
            span.getEvents().forEach(event -> event.getAttributes().forEach((key, value) ->
                    assertThat(String.valueOf(value)).as(span.getName() + " " + key).doesNotContain(MARKER)));
            span.getAttributes().forEach((key, value) ->
                    assertThat(String.valueOf(value)).as(span.getName() + " " + key).doesNotContain(MARKER));
        }

        ConsumerRecord<String, String> dltRecord = readDlt(sent.eventId);
        for (String name : List.of(KafkaHeaders.DLT_EXCEPTION_MESSAGE, KafkaHeaders.DLT_EXCEPTION_STACKTRACE,
                KafkaHeaders.DLT_KEY_EXCEPTION_MESSAGE, KafkaHeaders.DLT_KEY_EXCEPTION_STACKTRACE)) {
            assertThat(dltRecord.headers().headers(name)).as(name).isEmpty();
        }
        dltRecord.headers().forEach(header -> assertThat(new String(header.value(), StandardCharsets.UTF_8))
                .as("DLT header " + header.key()).doesNotContain(MARKER));
        assertThat(header(dltRecord, "x-failure-summary")).isEqualTo("IllegalArgumentException");
        assertThat(header(dltRecord, KafkaHeaders.DLT_EXCEPTION_CAUSE_FQCN)).isEqualTo(IllegalArgumentException.class.getName());
        assertThat(header(dltRecord, "traceparent")).isNotNull();
        // DLT payload는 재처리용 원본이므로 마커가 그대로 있다 (보호 대상이 아니라 정상 동작)
        assertThat(dltRecord.value()).contains(MARKER);
        assertThat(dltRecord.key()).isEqualTo(equipmentId.toString());
    }

    // ------------------------------------------------------------------ 검증 도우미

    private SpanData awaitSingleAttempt(Sent sent) {
        await().atMost(WAIT).until(() -> !processSpans(sent).isEmpty());
        // DLT send까지 기다린 뒤 다시 세어 재시도가 없었는지 확인한다
        awaitDltSend(sent);
        List<SpanData> attempts = processSpans(sent);
        assertThat(attempts).as("시도 span 수 (재시도 없음)").hasSize(1);
        SpanData attempt = attempts.getFirst();
        assertThat(attempt.getTraceId()).isEqualTo(sent.traceId);
        assertThat(attempt.getParentSpanId()).isEqualTo(sent.parentSpanId);
        assertThat(attempt.getKind()).isEqualTo(SpanKind.CONSUMER);
        assertThat(attempt.getAttributes().get(SOURCE_NAME)).isEqualTo(TOPIC);
        assertThat(attempt.getAttributes().get(OFFSET)).isEqualTo(String.valueOf(sent.offset));
        return attempt;
    }

    private SpanData awaitDltSend(Sent sent) {
        await().atMost(WAIT).until(() -> spanNamed(sent, DLT + " send") != null);
        return spanNamed(sent, DLT + " send");
    }

    private List<SpanData> processSpans(Sent sent) {
        return spansOf(sent.traceId).stream()
                .filter(span -> span.getName().equals(TOPIC + " process"))
                .sorted(Comparator.comparingLong(SpanData::getStartEpochNanos))
                .toList();
    }

    private SpanData spanNamed(Sent sent, String name) {
        return spansOf(sent.traceId).stream().filter(span -> span.getName().equals(name)).findFirst().orElse(null);
    }

    private List<SpanData> spansOf(String traceId) {
        return spanExporter.getFinishedSpanItems().stream().filter(span -> span.getTraceId().equals(traceId)).toList();
    }

    private void assertError(SpanData span, Class<? extends Throwable> type) {
        assertThat(span.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
        assertThat(exceptionEvent(span).getAttributes().get(EXCEPTION_TYPE)).isEqualTo(type.getName());
    }

    private static EventData exceptionEvent(SpanData span) {
        return span.getEvents().stream().filter(e -> e.getName().equals("exception")).findFirst()
                .orElseThrow(() -> new AssertionError("exception 이벤트 없음: " + span));
    }

    // 검증 증빙: 테스트가 보낸 메시지의 trace를 트리로 남긴다 (시각은 trace 첫 span 기준 ms, ID는 앞 8자리)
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
                out.append(String.format("    %-34s %-8s span=%s parent=%s start=+%dms end=+%dms status=%s exception=%s offset=%s%n",
                        span.getName(), span.getKind(), span.getSpanId().substring(0, 8), span.getParentSpanId().substring(0, 8),
                        TimeUnit.NANOSECONDS.toMillis(span.getStartEpochNanos() - base),
                        TimeUnit.NANOSECONDS.toMillis(span.getEndEpochNanos() - base),
                        span.getStatus().getStatusCode(), exception, span.getAttributes().get(OFFSET)));
            }
        }
        System.out.print(out);
        sentTraceIds.clear();
    }

    // ACK: DLT로 넘긴 뒤 다음 오프셋이 커밋되어야 한다
    private void awaitCommitted(long expectedOffset) {
        await().atMost(WAIT).untilAsserted(() -> {
            try (Admin admin = Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers()))) {
                Map<TopicPartition, OffsetAndMetadata> offsets = admin.listConsumerGroupOffsets(GROUP_ID)
                        .partitionsToOffsetAndMetadata().get(10, TimeUnit.SECONDS);
                OffsetAndMetadata committed = offsets.get(new TopicPartition(TOPIC, 0));
                assertThat(committed).isNotNull();
                assertThat(committed.offset()).isEqualTo(expectedOffset);
            }
        });
    }

    // DLT 토픽에서 eventId 헤더가 같은 레코드를 읽는다 (DLT Consumer가 없어 테스트가 직접 확인한다)
    private ConsumerRecord<String, String> readDlt(UUID eventId) {
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                ConsumerConfig.GROUP_ID_CONFIG, "dlt-reader-" + UUID.randomUUID(),
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class))) {
            consumer.subscribe(List.of(DLT));
            long deadline = System.nanoTime() + WAIT.toNanos();
            while (System.nanoTime() < deadline) {
                for (ConsumerRecord<String, String> record : consumer.poll(Duration.ofMillis(500))) {
                    if (eventId.toString().equals(header(record, "eventId"))) {
                        return record;
                    }
                }
            }
        }
        throw new AssertionError("DLT 레코드를 찾지 못했습니다. eventId=" + eventId);
    }

    private static String header(ConsumerRecord<String, String> record, String key) {
        Header header = record.headers().lastHeader(key);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------------ 발행

    // slot EquipmentAvailabilityPublisher와 같은 형식: key = equipmentId, 헤더 eventId·eventType (가상 데이터)
    private static String payload(UUID eventId, UUID equipmentId, String status) {
        return """
                {"eventId":"%s","eventType":"%s","occurredAt":"2026-11-10T10:00:00","equipmentId":"%s","institutionId":"%s",\
                "revision":1,"status":"%s","changedBy":"%s","reason":"가상 사유"}"""
                .formatted(eventId, EquipmentAvailabilityChangedEvent.TYPE, equipmentId, UUID.randomUUID(), status, UUID.randomUUID());
    }

    private Sent send(UUID equipmentId, UUID headerEventId, String payload) {
        return send(equipmentId, headerEventId, payload, record -> { });
    }

    private Sent send(UUID equipmentId, UUID headerEventId, String payload,
                      java.util.function.Consumer<ProducerRecord<String, String>> customizer) {
        String traceId = randomHex(32);
        String parentSpanId = randomHex(16);
        sentTraceIds.add(traceId);
        ProducerRecord<String, String> record = new ProducerRecord<>(TOPIC, equipmentId.toString(), payload);
        record.headers().add("eventId", headerEventId.toString().getBytes(StandardCharsets.UTF_8));
        record.headers().add("eventType", EquipmentAvailabilityChangedEvent.TYPE.getBytes(StandardCharsets.UTF_8));
        record.headers().add("traceparent", ("00-" + traceId + "-" + parentSpanId + "-01").getBytes(StandardCharsets.UTF_8));
        customizer.accept(record);
        try (KafkaProducer<String, String> producer = new KafkaProducer<>(Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class))) {
            RecordMetadata metadata = producer.send(record).get(10, TimeUnit.SECONDS);
            return new Sent(traceId, parentSpanId, headerEventId, metadata.offset());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String randomHex(int length) {
        return (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", "").substring(0, length);
    }

    private record Sent(String traceId, String parentSpanId, UUID eventId, long offset) {
    }
}
