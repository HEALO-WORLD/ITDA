package healoworld.referral_service.presentation.consumer;

import healoworld.referral_service.application.service.SlotResultService;
import healoworld.referral_service.domain.entity.Referral;
import healoworld.referral_service.domain.entity.Reservation;
import healoworld.referral_service.domain.enums.ReservationStatus;
import healoworld.referral_service.global.exception.BaseException;
import healoworld.referral_service.infrastructure.repository.ReferralRepository;
import healoworld.referral_service.infrastructure.repository.ReservationRepository;
import healoworld.referral_service.support.PostgresContainerSupport;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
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
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.kafka.KafkaContainer;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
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
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * slot-results(@Header·@Payload 파라미터 리스너, concurrency 3)의 자동 재시도와 DLT 이동이 남기는 Trace를 확인한다.
 * <p>
 * - 운영과 같게 slot-results 파티션 3개 + 리스너 concurrency 3으로 띄운다. 재시도 정책은 운영 KafkaConfig 그대로다
 * - 장애 주입은 SlotResultService spy로 서비스(트랜잭션) 진입 전에 실패시킨다 (DB 변경 없음).
 *   재시도 제외는 mock 없이 실제 업무 예외(없는 예약 → BaseException RESERVATION_NOT_FOUND)로 재현한다
 * - 메시지마다 고유 traceparent를 싣고 그 traceId로만 span을 고른다 (테스트 간 span 섞임 방지)
 * - 가상 데이터만 쓴다 (환자 이름은 "가상환자")
 */
@SpringBootTest(properties = {
        "spring.kafka.listener.auto-startup=true",
        "spring.kafka.consumer.group-id=" + SlotResultRetryTracingIntegrationTest.GROUP_ID,
        "management.tracing.sampling.probability=1.0",
        // Boot는 이 값이 false면 OTLP뿐 아니라 W3C 전파기(TextMapPropagator)도 noop으로 바꾼다. 테스트 의도를 명시한다
        "management.tracing.export.enabled=true",
        "management.tracing.export.otlp.enabled=false"
})
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class SlotResultRetryTracingIntegrationTest extends PostgresContainerSupport {

    static final String GROUP_ID = "referral-retry-tracing-test";
    private static final String TOPIC = "slot-results";
    private static final String DLT = "slot-results-dlt";
    private static final Duration WAIT = Duration.ofSeconds(60);
    private static final long GAP_LOWER_TOLERANCE_MS = 100;
    private static final long GAP_UPPER_TOLERANCE_MS = 3_000;

    private static final AttributeKey<String> EXCEPTION_TYPE = AttributeKey.stringKey("exception.type");
    private static final AttributeKey<String> OFFSET = AttributeKey.stringKey("messaging.kafka.message.offset");
    // docs/DISTRIBUTED_TRACING.md §9.2 TraceQL이 쓰는 속성: 소비 span은 source, 발행 span은 destination
    private static final AttributeKey<String> SOURCE_NAME = AttributeKey.stringKey("messaging.source.name");
    private static final AttributeKey<String> DESTINATION_NAME = AttributeKey.stringKey("messaging.destination.name");
    private static final AttributeKey<String> PARTITION = AttributeKey.stringKey("messaging.kafka.source.partition");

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
        // 운영(docker-compose kafka-init)과 같은 파티션 3개. DLT도 같은 파티션 번호로 보내므로 3개로 둔다
        @Bean
        NewTopic slotResults() {
            return TopicBuilder.name(TOPIC).partitions(3).replicas(1).build();
        }

        @Bean
        NewTopic slotResultsDlt() {
            return TopicBuilder.name(DLT).partitions(3).replicas(1).build();
        }

        // 성공 처리 시 Outbox가 BookSlot을 발행하는 토픽, equipment-events 리스너 구독 토픽
        @Bean
        NewTopic slotCommands() {
            return TopicBuilder.name("slot-commands").partitions(1).replicas(1).build();
        }

        @Bean
        NewTopic equipmentEvents() {
            return TopicBuilder.name("equipment-events").partitions(1).replicas(1).build();
        }

        @Bean
        NewTopic equipmentEventsDlt() {
            return TopicBuilder.name("equipment-events-dlt").partitions(1).replicas(1).build();
        }

        @Bean
        InMemorySpanExporter inMemorySpanExporter() {
            return InMemorySpanExporter.create();
        }
    }

    @Autowired private InMemorySpanExporter spanExporter;
    @Autowired private ReferralRepository referralRepository;
    @Autowired private ReservationRepository reservationRepository;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private PlatformTransactionManager transactionManager;
    @MockitoSpyBean private SlotResultService slotResultService;

    private final List<UUID> referralIds = new ArrayList<>();
    private final List<UUID> eventIds = new ArrayList<>();
    private final List<String> sentTraceIds = new ArrayList<>();

    @AfterEach
    void cleanUp(TestInfo testInfo) {
        printTraceTrees(testInfo);
        for (UUID eventId : eventIds) {
            jdbcTemplate.update("delete from p_consumed_events where id = ?", eventId);
            jdbcTemplate.update("delete from p_dead_letter_events where event_id = ?", eventId.toString());
        }
        for (UUID referralId : referralIds) {
            jdbcTemplate.update("delete from p_referral_histories where referral_id = ?", referralId);
            jdbcTemplate.update("delete from p_outbox_events where aggregate_id in "
                    + "(select id from p_reservations where referral_id = ?)", referralId);
            jdbcTemplate.update("delete from p_reservations where referral_id = ?", referralId);
            jdbcTemplate.update("delete from p_referrals where id = ?", referralId);
        }
    }

    @Test
    @DisplayName("재시도 후 성공: 시도 2번, 형제 span ERROR→UNSET, 간격 ≥ 1초. 예약 HELD·BookSlot 1건·inbox 1건, 오프셋 커밋")
    void transientFailureThenSucceeds() {
        doThrow(new IllegalStateException("가상 일시 오류")).doCallRealMethod()
                .when(slotResultService).handle(any(), any(), any());
        Reserved reserved = requestedReservation();
        Sent sent = sendSlotHeld(reserved.slotId(), reserved.reservationId());

        List<SpanData> attempts = awaitProcessSpans(sent, 2);
        awaitCommitted(sent);

        assertSiblingsOf(sent, attempts);
        assertError(attempts.get(0), IllegalStateException.class);
        assertThat(attempts.get(1).getStatus().getStatusCode()).isEqualTo(StatusCode.UNSET);
        assertGaps(attempts, 1_000);
        verify(slotResultService, times(2)).handle(any(), any(), any());
        assertThat(reservationStatus(reserved.reservationId())).isEqualTo(ReservationStatus.HELD.name());
        assertThat(count("select count(*) from p_outbox_events where aggregate_id = ? and event_type = 'BookSlot'",
                reserved.reservationId())).isEqualTo(1);
        assertThat(count("select count(*) from p_consumed_events where id = ?", sent.eventId)).isEqualTo(1);
        assertThat(spansOf(sent.traceId)).noneMatch(span -> span.getName().startsWith(DLT));
    }

    @Test
    @DisplayName("재시도 소진 → DLT: 시도 4번(ERROR), DLT send 부모는 4번째 시도, DLT process 부모는 DLT send. 같은 파티션의 DLT에 저장 1건")
    void retriesExhaustedThenDeadLettered() {
        doThrow(new IllegalStateException("가상 처리 실패")).when(slotResultService).handle(any(), any(), any());
        Reserved reserved = requestedReservation();
        Sent sent = sendSlotHeld(reserved.slotId(), reserved.reservationId());

        List<SpanData> attempts = awaitProcessSpans(sent, 4);
        DltSpans dlt = awaitDltSpans(sent);
        awaitCommitted(sent);

        assertSiblingsOf(sent, attempts);
        attempts.forEach(attempt -> assertError(attempt, IllegalStateException.class));
        assertGaps(attempts, 1_000, 1_000, 1_000);
        assertDltChain(attempts.getLast(), dlt);
        // DeadLetterPublishingRecoverer는 원본과 같은 파티션 번호의 DLT로 보낸다
        assertThat(dlt.process.getAttributes().get(PARTITION)).isEqualTo(String.valueOf(sent.partition));
        verify(slotResultService, times(4)).handle(any(), any(), any());
        assertThat(reservationStatus(reserved.reservationId())).isEqualTo(ReservationStatus.REQUESTED.name());
        assertThat(count("select count(*) from p_consumed_events where id = ?", sent.eventId)).isZero();
        assertDeadLetterSaved(sent, IllegalStateException.class);
    }

    @Test
    @DisplayName("재시도 제외(실제 업무 예외 RESERVATION_NOT_FOUND): 시도 1번 ERROR(BaseException) 후 바로 DLT, DLT 저장 1건")
    void notRetryableBusinessFailureGoesToDltImmediately() {
        Sent sent = sendSlotHeld(UUID.randomUUID(), UUID.randomUUID());

        List<SpanData> attempts = awaitProcessSpans(sent, 1);
        DltSpans dlt = awaitDltSpans(sent);
        awaitCommitted(sent);

        assertSiblingsOf(sent, attempts);
        assertError(attempts.getFirst(), BaseException.class);
        assertDltChain(attempts.getFirst(), dlt);
        verify(slotResultService, times(1)).handle(any(), any(), any());
        assertDeadLetterSaved(sent, BaseException.class);
    }

    // ------------------------------------------------------------------ span 검증

    private void assertSiblingsOf(Sent sent, List<SpanData> attempts) {
        assertThat(attempts).allSatisfy(span -> {
            assertThat(span.getTraceId()).isEqualTo(sent.traceId);
            assertThat(span.getParentSpanId()).isEqualTo(sent.parentSpanId);
            assertThat(span.getKind()).isEqualTo(SpanKind.CONSUMER);
            assertThat(span.getAttributes().get(SOURCE_NAME)).isEqualTo(TOPIC);
            assertThat(span.getAttributes().get(PARTITION)).isEqualTo(String.valueOf(sent.partition));
            assertThat(span.getAttributes().get(OFFSET)).isEqualTo(String.valueOf(sent.offset));
        });
        assertThat(attempts).extracting(SpanData::getSpanId).doesNotHaveDuplicates();
    }

    private void assertError(SpanData span, Class<? extends Throwable> type) {
        assertThat(span.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
        String recorded = span.getEvents().stream().filter(e -> e.getName().equals("exception"))
                .map(e -> e.getAttributes().get(EXCEPTION_TYPE)).findFirst()
                .orElseThrow(() -> new AssertionError("exception 이벤트 없음: " + span));
        assertThat(recorded).isEqualTo(type.getName());
    }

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

    // 검증 증빙: 테스트가 보낸 메시지의 trace를 트리로 남긴다 (시각은 trace 첫 span 기준 ms, ID는 앞 8자리)
    private void printTraceTrees(TestInfo testInfo) {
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
                out.append(String.format("    %-26s %-8s span=%s parent=%s start=+%dms end=+%dms status=%s exception=%s partition=%s offset=%s%n",
                        span.getName(), span.getKind(), span.getSpanId().substring(0, 8), span.getParentSpanId().substring(0, 8),
                        TimeUnit.NANOSECONDS.toMillis(span.getStartEpochNanos() - base),
                        TimeUnit.NANOSECONDS.toMillis(span.getEndEpochNanos() - base),
                        span.getStatus().getStatusCode(), exception,
                        span.getAttributes().get(PARTITION), span.getAttributes().get(OFFSET)));
            }
        }
        System.out.print(out);
        sentTraceIds.clear();
    }

    // ------------------------------------------------------------------ 데이터 검증

    private void assertDeadLetterSaved(Sent sent, Class<? extends Throwable> cause) {
        await().atMost(WAIT).until(() -> count("select count(*) from p_dead_letter_events where event_id = ?",
                sent.eventId.toString()) > 0);
        Map<String, Object> row = jdbcTemplate.queryForMap(
                "select original_topic, original_partition, original_offset, exception_class, dead_letter_status "
                        + "from p_dead_letter_events where event_id = ?", sent.eventId.toString());
        assertThat(row.get("original_topic")).isEqualTo(TOPIC);
        assertThat(((Number) row.get("original_partition")).intValue()).isEqualTo(sent.partition);
        assertThat(((Number) row.get("original_offset")).longValue()).isEqualTo(sent.offset);
        assertThat(row.get("exception_class")).isEqualTo(cause.getName());
        assertThat(row.get("dead_letter_status")).isEqualTo("PENDING");
    }

    private String reservationStatus(UUID reservationId) {
        return jdbcTemplate.queryForObject("select reservation_status from p_reservations where id = ?",
                String.class, reservationId);
    }

    private long count(String sql, Object arg) {
        Long value = jdbcTemplate.queryForObject(sql, Long.class, arg);
        return value == null ? 0 : value;
    }

    // ACK: 성공하거나 DLT로 넘긴 뒤 해당 파티션의 다음 오프셋이 커밋되어야 한다
    private void awaitCommitted(Sent sent) {
        await().atMost(WAIT).untilAsserted(() -> assertThat(committedOffset(sent.partition)).isEqualTo(sent.offset + 1));
    }

    private static long committedOffset(int partition) throws Exception {
        try (Admin admin = Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers()))) {
            Map<TopicPartition, OffsetAndMetadata> offsets = admin.listConsumerGroupOffsets(GROUP_ID)
                    .partitionsToOffsetAndMetadata().get(10, TimeUnit.SECONDS);
            OffsetAndMetadata committed = offsets.get(new TopicPartition(TOPIC, partition));
            return committed == null ? -1 : committed.offset();
        }
    }

    // ------------------------------------------------------------------ 준비·발행

    private record Reserved(UUID reservationId, UUID slotId) {
    }

    // REQUESTED 상태의 첫 예약 (HoldRequested를 보낸 직후 상태). 가상 데이터
    private Reserved requestedReservation() {
        LocalDateTime startsAt = LocalDateTime.now().plusDays(3).withHour(10).withMinute(0).withSecond(0).withNano(0);
        UUID slotId = UUID.randomUUID();
        return new TransactionTemplate(transactionManager).execute(status -> {
            Referral referral = referralRepository.save(Referral.create(UUID.randomUUID(), UUID.randomUUID(),
                    UUID.randomUUID(), "가상환자", UUID.randomUUID()));
            Reservation reservation = Reservation.create(referral, 1, slotId, UUID.randomUUID(), UUID.randomUUID(),
                    startsAt, startsAt, startsAt.plusHours(1));
            reservationRepository.save(reservation);
            referral.assignReservation(reservation.getId());
            referralIds.add(referral.getId());
            return new Reserved(reservation.getId(), slotId);
        });
    }

    // slot의 발행 span을 흉내 낸 고유 traceparent를 싣는다 (형식은 slot OutboxPublisher와 같음: key = slotId)
    private Sent sendSlotHeld(UUID slotId, UUID reservationId) {
        UUID eventId = UUID.randomUUID();
        eventIds.add(eventId);
        String traceId = randomHex(32);
        String parentSpanId = randomHex(16);
        sentTraceIds.add(traceId);
        String payload = """
                {"eventId":"%s","eventType":"SlotHeld","occurredAt":"2026-11-11T10:00:00","slotId":"%s","reservationId":"%s"}
                """.formatted(eventId, slotId, reservationId).strip();
        ProducerRecord<String, String> record = new ProducerRecord<>(TOPIC, slotId.toString(), payload);
        record.headers().add("eventId", eventId.toString().getBytes(StandardCharsets.UTF_8));
        record.headers().add("eventType", "SlotHeld".getBytes(StandardCharsets.UTF_8));
        record.headers().add("traceparent", ("00-" + traceId + "-" + parentSpanId + "-01").getBytes(StandardCharsets.UTF_8));
        try (KafkaProducer<String, String> producer = new KafkaProducer<>(Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class))) {
            RecordMetadata metadata = producer.send(record).get(10, TimeUnit.SECONDS);
            return new Sent(traceId, parentSpanId, eventId, metadata.partition(), metadata.offset());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String randomHex(int length) {
        return (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", "").substring(0, length);
    }

    private record Sent(String traceId, String parentSpanId, UUID eventId, int partition, long offset) {
    }

    private record DltSpans(SpanData send, SpanData process) {
    }
}
