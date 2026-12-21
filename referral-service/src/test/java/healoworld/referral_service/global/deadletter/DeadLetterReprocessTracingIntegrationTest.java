package healoworld.referral_service.global.deadletter;

import healoworld.referral_service.application.service.SlotResultService;
import healoworld.referral_service.domain.entity.Referral;
import healoworld.referral_service.domain.entity.Reservation;
import healoworld.referral_service.domain.enums.ReservationStatus;
import healoworld.referral_service.infrastructure.repository.ReferralRepository;
import healoworld.referral_service.infrastructure.repository.ReservationRepository;
import healoworld.referral_service.support.PostgresContainerSupport;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.data.LinkData;
import io.opentelemetry.sdk.trace.data.SpanData;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.kafka.KafkaContainer;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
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

/**
 * referral의 실패 메시지 재처리(slot-results)가 원본 실패 trace와 Span Link로 이어지는지 실제 경로로 확인한다.
 * slot-service의 같은 이름 테스트보다 범위를 줄였다 (공통 로직 · 실패·권한 분기는 단위 테스트와 slot 통합 테스트가 본다)
 * <p>
 * - 앱 전체 컨텍스트 + Testcontainers Kafka·Postgres. 관리자 재처리는 실제 HTTP 요청(RANDOM_PORT)으로 부른다
 * - 장애 주입은 SlotResultService spy(IllegalArgumentException = 재시도 없이 바로 DLT)
 * - 가상 데이터만 쓴다 (환자 이름은 "가상환자")
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.kafka.listener.auto-startup=true",
        "spring.kafka.consumer.group-id=" + DeadLetterReprocessTracingIntegrationTest.GROUP_ID,
        "management.tracing.sampling.probability=1.0",
        "management.tracing.export.enabled=true",
        "management.tracing.export.otlp.enabled=false"
})
@ActiveProfiles("test")
@Import(DeadLetterReprocessTracingIntegrationTest.TestConfig.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class DeadLetterReprocessTracingIntegrationTest extends PostgresContainerSupport {

    static final String GROUP_ID = "referral-dlt-reprocess-tracing-test";
    private static final String TOPIC = "slot-results";
    private static final String DLT = "slot-results-dlt";
    private static final String REPROCESS_SPAN = DeadLetterReprocessTracing.SPAN_NAME;
    private static final String SERVER_SPAN = "http post /api/v1/referral-dead-letters/{deadLetterId}/reprocess";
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
        NewTopic slotResults() {
            return TopicBuilder.name(TOPIC).partitions(3).replicas(1).build();
        }

        @Bean
        NewTopic slotResultsDlt() {
            return TopicBuilder.name(DLT).partitions(3).replicas(1).build();
        }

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

    @LocalServerPort private int port;
    @Autowired private InMemorySpanExporter spanExporter;
    @Autowired private DeadLetterEventRepository deadLetterEventRepository;
    @Autowired private ReferralRepository referralRepository;
    @Autowired private ReservationRepository reservationRepository;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private PlatformTransactionManager transactionManager;
    @MockitoSpyBean private SlotResultService slotResultService;

    private final HttpClient http = HttpClient.newHttpClient();
    private final List<String> traceIds = new ArrayList<>();
    private final List<UUID> eventIds = new ArrayList<>();
    private final List<UUID> referralIds = new ArrayList<>();

    @AfterEach
    void cleanUp(TestInfo testInfo) {
        StringBuilder out = new StringBuilder("\n[trace-tree] ").append(testInfo.getDisplayName()).append('\n');
        for (String traceId : traceIds) {
            out.append("  trace=").append(traceId).append('\n');
            spansOf(traceId).stream().sorted(Comparator.comparingLong(SpanData::getStartEpochNanos)).forEach(span ->
                    out.append(String.format("    %-66s %-8s span=%s parent=%s status=%s links=%s%n",
                            span.getName(), span.getKind(), span.getSpanId(), span.getParentSpanId(), span.getStatus().getStatusCode(),
                            span.getLinks().stream().map(l -> l.getSpanContext().getTraceId() + "/" + l.getSpanContext().getSpanId()).toList())));
        }
        System.out.print(out);
        traceIds.clear();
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
        eventIds.clear();
        referralIds.clear();
    }

    @Test
    @DisplayName("1. 최초 실패 → DLT 저장(trace_parent = DLT send span) → 관리자 재처리: 관리자 API 자식 재처리 span이 원본을 Link하고, 재소비 성공으로 예약 HELD")
    void reprocessLinksToOriginalFailure() throws Exception {
        Reserved reserved = requestedReservation();
        doThrow(new IllegalArgumentException("가상 형식 오류")).doCallRealMethod()
                .when(slotResultService).handle(any(), any(), any());
        Sent sent = sendSlotHeld(reserved.slotId, reserved.reservationId);

        DeadLetterEvent saved = awaitDeadLetter(sent.eventId, 1).getFirst();
        SpanData dltSend = awaitSpan(sent.traceId, DLT + " send");
        assertThat(saved.getTraceParent()).isEqualTo("00-" + sent.traceId + "-" + dltSend.getSpanId() + "-"
                + dltSend.getSpanContext().getTraceFlags().asHex());

        String adminTraceId = randomHex(32);
        String clientSpanId = randomHex(16);
        HttpResponse<String> response = reprocess(saved.getId(), adminTraceId, clientSpanId);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).doesNotContain(sent.traceId).doesNotContain("traceparent");

        SpanData server = awaitSpan(adminTraceId, SERVER_SPAN);
        SpanData reprocessSpan = awaitSpan(adminTraceId, REPROCESS_SPAN);
        SpanData republish = awaitSpan(adminTraceId, TOPIC + " send");
        SpanData reconsume = awaitSpan(adminTraceId, TOPIC + " process");

        assertThat(server.getParentSpanId()).isEqualTo(clientSpanId);
        assertThat(reprocessSpan.getParentSpanId()).isEqualTo(server.getSpanId());
        assertThat(reprocessSpan.getAttributes().get(TOPIC_TAG)).isEqualTo(TOPIC);
        assertThat(reprocessSpan.getAttributes().size()).isEqualTo(1);
        assertLinkedTo(reprocessSpan, sent.traceId, dltSend.getSpanId());
        assertThat(republish.getParentSpanId()).isEqualTo(reprocessSpan.getSpanId());
        assertThat(reconsume.getParentSpanId()).isEqualTo(republish.getSpanId());
        assertThat(reconsume.getStatus().getStatusCode()).isEqualTo(StatusCode.UNSET);
        assertThat(spansOf(sent.traceId)).noneMatch(span -> span.getName().equals(REPROCESS_SPAN));

        assertThat(deadLetterEventRepository.findById(saved.getId()).orElseThrow().getDeadLetterStatus())
                .isEqualTo(DeadLetterStatus.REPROCESSED);
        await().atMost(WAIT).until(() -> reservationRepository.findById(reserved.reservationId).orElseThrow()
                .getReservationStatus() == ReservationStatus.HELD);
    }

    @Test
    @DisplayName("2. 재처리 후 다시 실패 → 재-DLT 행의 trace_parent는 재처리 trace의 DLT send span을 가리킨다")
    void reDeadLetterPointsToReprocessTrace() throws Exception {
        Reserved reserved = requestedReservation();
        doThrow(new IllegalArgumentException("가상 형식 오류")).when(slotResultService).handle(any(), any(), any());
        Sent sent = sendSlotHeld(reserved.slotId, reserved.reservationId);
        DeadLetterEvent first = awaitDeadLetter(sent.eventId, 1).getFirst();

        String adminTraceId = randomHex(32);
        assertThat(reprocess(first.getId(), adminTraceId, randomHex(16)).statusCode()).isEqualTo(200);

        DeadLetterEvent second = awaitDeadLetter(sent.eventId, 2).stream()
                .filter(row -> !row.getId().equals(first.getId())).findFirst().orElseThrow();
        SpanData reDltSend = awaitSpan(adminTraceId, DLT + " send");
        assertThat(second.getTraceParent()).isEqualTo("00-" + adminTraceId + "-" + reDltSend.getSpanId() + "-"
                + reDltSend.getSpanContext().getTraceFlags().asHex());
        assertThat(second.getDeadLetterStatus()).isEqualTo(DeadLetterStatus.PENDING);
    }

    @Test
    @DisplayName("3. trace_parent가 없는 기존 행(null)은 Link 없이 정상 재처리된다")
    void legacyRowReprocessesWithoutLink() throws Exception {
        Reserved reserved = requestedReservation();
        UUID eventId = UUID.randomUUID();
        eventIds.add(eventId);
        DeadLetterEvent legacy = deadLetterEventRepository.save(DeadLetterEvent.create(TOPIC, 0, 1_000_000L,
                reserved.slotId.toString(), eventId.toString(), "SlotHeld", slotHeldPayload(eventId, reserved),
                "java.lang.IllegalArgumentException", "IllegalArgumentException", null));

        String adminTraceId = randomHex(32);
        assertThat(reprocess(legacy.getId(), adminTraceId, randomHex(16)).statusCode()).isEqualTo(200);

        SpanData reprocessSpan = awaitSpan(adminTraceId, REPROCESS_SPAN);
        assertThat(reprocessSpan.getLinks()).isEmpty();
        assertThat(reprocessSpan.getParentSpanId()).isEqualTo(awaitSpan(adminTraceId, SERVER_SPAN).getSpanId());
        assertThat(awaitSpan(adminTraceId, TOPIC + " send").getParentSpanId()).isEqualTo(reprocessSpan.getSpanId());
        await().atMost(WAIT).until(() -> reservationRepository.findById(reserved.reservationId).orElseThrow()
                .getReservationStatus() == ReservationStatus.HELD);
    }

    // ------------------------------------------------------------------

    private static void assertLinkedTo(SpanData span, String traceId, String spanId) {
        assertThat(span.getLinks()).hasSize(1);
        LinkData link = span.getLinks().getFirst();
        assertThat(link.getSpanContext().getTraceId()).isEqualTo(traceId);
        assertThat(link.getSpanContext().getSpanId()).isEqualTo(spanId);
        assertThat(link.getSpanContext().isSampled()).isTrue();
        assertThat(link.getAttributes().isEmpty()).isTrue();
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
        return deadLetterEventRepository.findAll().stream().filter(event -> eventId.toString().equals(event.getEventId())).toList();
    }

    private HttpResponse<String> reprocess(UUID deadLetterId, String traceId, String parentSpanId) throws Exception {
        traceIds.add(traceId);
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/referral-dead-letters/" + deadLetterId + "/reprocess"))
                .header("X-User-Id", UUID.randomUUID().toString())
                .header("X-Role", "ADMIN")
                .header("traceparent", "00-" + traceId + "-" + parentSpanId + "-01")
                .POST(HttpRequest.BodyPublishers.noBody())
                .timeout(Duration.ofSeconds(30))
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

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

    private static String slotHeldPayload(UUID eventId, Reserved reserved) {
        return """
                {"eventId":"%s","eventType":"SlotHeld","occurredAt":"2026-11-11T10:00:00","slotId":"%s","reservationId":"%s"}
                """.formatted(eventId, reserved.slotId, reserved.reservationId).strip();
    }

    private Sent sendSlotHeld(UUID slotId, UUID reservationId) {
        UUID eventId = UUID.randomUUID();
        eventIds.add(eventId);
        String traceId = randomHex(32);
        traceIds.add(traceId);
        ProducerRecord<String, String> record = new ProducerRecord<>(TOPIC, slotId.toString(),
                slotHeldPayload(eventId, new Reserved(reservationId, slotId)));
        record.headers().add("eventId", eventId.toString().getBytes(StandardCharsets.UTF_8));
        record.headers().add("eventType", "SlotHeld".getBytes(StandardCharsets.UTF_8));
        record.headers().add("traceparent", ("00-" + traceId + "-" + randomHex(16) + "-01").getBytes(StandardCharsets.UTF_8));
        try (KafkaProducer<String, String> producer = new KafkaProducer<>(Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class))) {
            producer.send(record).get(10, TimeUnit.SECONDS);
            return new Sent(traceId, eventId);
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
