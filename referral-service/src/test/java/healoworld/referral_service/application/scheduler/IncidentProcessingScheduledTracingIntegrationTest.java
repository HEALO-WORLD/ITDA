package healoworld.referral_service.application.scheduler;

import healoworld.referral_service.application.service.EquipmentIncidentService;
import healoworld.referral_service.application.service.IncidentProcessingService;
import healoworld.referral_service.application.service.NotificationService;
import healoworld.referral_service.domain.entity.IncidentReferral;
import healoworld.referral_service.domain.entity.Referral;
import healoworld.referral_service.domain.entity.Reservation;
import healoworld.referral_service.infrastructure.repository.IncidentReferralRepository;
import healoworld.referral_service.infrastructure.repository.ReferralRepository;
import healoworld.referral_service.infrastructure.repository.ReservationRepository;
import healoworld.referral_service.support.PostgresContainerSupport;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.SpanId;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.data.EventData;
import io.opentelemetry.sdk.trace.data.LinkData;
import io.opentelemetry.sdk.trace.data.SpanData;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.mockito.Mockito;
import org.mockito.invocation.InvocationOnMock;
import org.slf4j.MDC;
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
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * 실제 Kafka(equipment-events) 소비 → 장애 등록(trace_parent 기록) → 실제 @Scheduled 스케줄러 실행 → 작업 span Link까지 확인한다.
 * <p>
 * - 스케줄러는 운영 코드 그대로 @Scheduled로 돈다(fixed-delay만 300ms로 줄임). 직접 호출하지 않는다
 * - 다른 테스트가 남긴 작업을 건드리지 않도록 findReadyTaskIds 결과를 이 테스트가 허용한 작업으로만 거른다(spy).
 *   허용 전에는 빈 결과라 "한 배치에 여러 장애" 상황을 결정적으로 만들 수 있다
 * - 업무 결과(예약·의뢰·이력·알림·작업 상태)를 span 결과와 함께 확인한다. 기존 업무 검증은 각 업무 테스트가 맡는다
 * - 가상 데이터만 쓴다. 환자 이름에 민감 정보 표식(MARKER)을 넣고 span에 남지 않는지 본다
 */
@SpringBootTest(properties = {
        "spring.kafka.listener.auto-startup=true",
        "spring.kafka.consumer.group-id=referral-incident-tracing-test",
        "itda.incident-processing.scheduler.enabled=true",
        "itda.incident-processing.scheduler.fixed-delay-ms=300",
        "itda.incident-processing.scheduler.initial-delay-ms=0",
        // FAILED 후 재시도를 테스트 시간 안에 보기 위해서만 줄인다 (재시도 정책 자체는 같다)
        "itda.incident-processing.retry-delay=PT1S",
        "management.tracing.sampling.probability=1.0",
        "management.tracing.export.enabled=true",
        "management.tracing.export.otlp.enabled=false"
})
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class IncidentProcessingScheduledTracingIntegrationTest extends PostgresContainerSupport {

    private static final String TOPIC = "equipment-events";
    private static final String TASK_SPAN = "incident task process";
    private static final String CONSUMER_SPAN = TOPIC + " process";
    private static final Duration WAIT = Duration.ofSeconds(60);
    private static final String MARKER = "가상환자STEP4표식";
    private static final Pattern UUID_PATTERN =
            Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    private static final AttributeKey<String> OUTCOME = AttributeKey.stringKey("incident.task.outcome");
    private static final AttributeKey<String> RESULT_CODE = AttributeKey.stringKey("incident.task.result_code");
    private static final AttributeKey<String> FAILURE_KIND = AttributeKey.stringKey("incident.task.failure_kind");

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
        NewTopic equipmentEvents() {
            return TopicBuilder.name(TOPIC).partitions(1).replicas(1).build();
        }

        @Bean
        NewTopic equipmentEventsDlt() {
            return TopicBuilder.name(TOPIC + "-dlt").partitions(1).replicas(1).build();
        }

        @Bean
        NewTopic slotResults() {
            return TopicBuilder.name("slot-results").partitions(1).replicas(1).build();
        }

        @Bean
        NewTopic slotResultsDlt() {
            return TopicBuilder.name("slot-results-dlt").partitions(1).replicas(1).build();
        }

        @Bean
        NewTopic slotCommands() {
            return TopicBuilder.name("slot-commands").partitions(1).replicas(1).build();
        }

        @Bean
        InMemorySpanExporter inMemorySpanExporter() {
            return InMemorySpanExporter.create();
        }
    }

    @Autowired private InMemorySpanExporter spanExporter;
    @Autowired private ReferralRepository referralRepository;
    @Autowired private ReservationRepository reservationRepository;
    @Autowired private EquipmentIncidentService equipmentIncidentService;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private Tracer tracer;
    @MockitoSpyBean private IncidentReferralRepository incidentReferralRepository;
    @MockitoSpyBean private IncidentProcessingService incidentProcessingService;
    @MockitoSpyBean private NotificationService notificationService;

    // 스케줄러가 볼 수 있는 작업 (이 테스트가 허용한 것만)
    private final Set<UUID> allowedTasks = ConcurrentHashMap.newKeySet();
    private final List<UUID> referralIds = new ArrayList<>();
    private final List<UUID> equipmentIds = new ArrayList<>();
    private final List<String> sentTraceIds = new ArrayList<>();
    // 처리 호출 전·후의 MDC(스케줄러 span)와 T2 안의 MDC(작업 span)
    private final List<Map<String, String>> mdcAroundProcess = new CopyOnWriteArrayList<>();
    private final List<Map<String, String>> mdcInsideT2 = new CopyOnWriteArrayList<>();

    @BeforeEach
    void gateScheduler() {
        doAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            List<UUID> ready = (List<UUID>) real(invocation);
            return ready.stream().filter(allowedTasks::contains).toList();
        }).when(incidentReferralRepository).findReadyTaskIds(any(), any(), any(), any(), any());
        doAnswer(invocation -> {
            mdcAroundProcess.add(mdc("before"));
            Object outcome = invocation.callRealMethod();
            mdcAroundProcess.add(mdc("after"));
            return outcome;
        }).when(incidentProcessingService).processWithTraceLink(any(), any());
        doAnswer(invocation -> {
            mdcInsideT2.add(mdc("t2"));
            return invocation.callRealMethod();
        }).when(notificationService).createRescheduleRequired(any(), any());
    }

    @AfterEach
    void cleanUp(TestInfo testInfo) {
        allowedTasks.clear();
        printTraces(testInfo);
        for (UUID equipmentId : equipmentIds) {
            List<UUID> incidents = jdbcTemplate.queryForList(
                    "select id from p_equipment_incidents where equipment_id = ?", UUID.class, equipmentId);
            for (UUID incidentId : incidents) {
                jdbcTemplate.update("delete from p_notifications where incident_referral_id in "
                        + "(select id from p_incident_referrals where incident_id = ?)", incidentId);
                jdbcTemplate.update("delete from p_incident_referrals where incident_id = ?", incidentId);
                jdbcTemplate.update("delete from p_equipment_incidents where id = ?", incidentId);
            }
        }
        for (UUID referralId : referralIds) {
            jdbcTemplate.update("delete from p_notifications where referral_id = ?", referralId);
            jdbcTemplate.update("delete from p_referral_histories where referral_id = ?", referralId);
            jdbcTemplate.update("delete from p_reservations where referral_id = ?", referralId);
            jdbcTemplate.update("delete from p_referrals where id = ?", referralId);
        }
    }

    // ------------------------------------------------------------------ 시나리오

    @Test
    @DisplayName("서로 다른 장애 2건의 작업을 실제 @Scheduled 한 회차가 처리: 같은 스케줄러 span의 자식, 작업별로 자기 장애 소비 span을 Link")
    void oneScheduledBatchLinksEachIncident() {
        Booking a = booking(true);
        Booking b = booking(true);
        Sent sentA = sendDowntime(a.equipmentId);
        Sent sentB = sendDowntime(b.equipmentId);
        Incident incidentA = awaitIncident(sentA, 1);
        Incident incidentB = awaitIncident(sentB, 1);

        allow(incidentA.taskIds, incidentB.taskIds);
        awaitTaskStatus(incidentA.taskIds.getFirst(), "SUCCEEDED");
        awaitTaskStatus(incidentB.taskIds.getFirst(), "SUCCEEDED");

        SpanData taskA = taskSpanLinkedTo(incidentA.consumer);
        SpanData taskB = taskSpanLinkedTo(incidentB.consumer);
        // 같은 스케줄러 회차(같은 trace, 같은 부모)
        assertThat(taskA.getTraceId()).isEqualTo(taskB.getTraceId());
        assertThat(taskA.getParentSpanId()).isEqualTo(taskB.getParentSpanId());
        SpanData scheduler = schedulerSpanOf(taskA);
        assertThat(scheduler.getTraceId()).isNotIn(sentA.traceId, sentB.traceId);
        for (SpanData task : List.of(taskA, taskB)) {
            assertThat(task.getLinks()).hasSize(1);
            assertThat(task.getAttributes().get(OUTCOME)).isEqualTo("SUCCEEDED");
            assertThat(task.getAttributes().get(RESULT_CODE)).isEqualTo("RESCHEDULE_REQUIRED");
            assertThat(task.getStatus().getStatusCode()).isNotEqualTo(StatusCode.ERROR);
        }
        // 업무 결과: T2 커밋과 span 결과가 일치
        for (Booking booking : List.of(a, b)) {
            assertThat(reservationStatus(booking)).isEqualTo("BLOCKED");
            assertThat(referralStatus(booking)).isEqualTo("NEEDS_RESCHEDULE");
            assertThat(blockedHistories(booking)).isEqualTo(1);
            assertThat(notifications(booking)).isPositive();
        }
        assertThat(resultCode(incidentA.taskIds.getFirst())).isEqualTo("RESCHEDULE_REQUIRED");
        // MDC: 처리 전·후는 스케줄러 span, T2 안은 작업 span
        assertThat(mdcAroundProcess).isNotEmpty().allSatisfy(mdc -> {
            assertThat(mdc.get("traceId")).isEqualTo(scheduler.getTraceId());
            assertThat(mdc.get("spanId")).isEqualTo(scheduler.getSpanId());
        });
        assertThat(mdcInsideT2).extracting(mdc -> mdc.get("spanId"))
                .containsExactlyInAnyOrder(taskA.getSpanId(), taskB.getSpanId());
        assertNoSensitiveData();
    }

    @Test
    @DisplayName("FAILED 후 재시도 성공: 회차마다 다른 스케줄러 trace, 두 작업 span 모두 같은 장애를 Link. FAILED는 ERROR+분류, 재시도는 SUCCEEDED")
    void failedThenRetrySucceeds() {
        Booking booking = booking(false);   // 의뢰 PENDING + 예약 CONFIRMED (Saga 진행 중) → RETRYABLE
        Sent sent = sendDowntime(booking.equipmentId);
        Incident incident = awaitIncident(sent, 1);
        UUID taskId = incident.taskIds.getFirst();

        allow(incident.taskIds);
        awaitTaskStatus(taskId, "FAILED");
        SpanData failed = taskSpanLinkedTo(incident.consumer);
        assertThat(failed.getAttributes().get(OUTCOME)).isEqualTo("FAILED");
        assertThat(failed.getAttributes().get(FAILURE_KIND)).isEqualTo("RETRYABLE");
        assertThat(failed.getAttributes().get(RESULT_CODE)).isNull();
        assertThat(failed.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
        assertThat(failed.getStatus().getDescription()).isEqualTo("incident task failed");
        assertThat(lastError(taskId)).startsWith("[RETRYABLE]");

        confirmReferral(booking);
        awaitTaskStatus(taskId, "SUCCEEDED");
        // span은 일괄 내보내기(BatchSpanProcessor)로 DB 커밋보다 늦게 도착한다
        await().atMost(WAIT).until(() -> taskSpansLinkedTo(incident.consumer).stream()
                .anyMatch(span -> "SUCCEEDED".equals(span.getAttributes().get(OUTCOME))));

        // 확정 전까지 1초 간격 재시도가 FAILED로 여러 번 남을 수 있다. 시도마다 다른 스케줄러 trace, 마지막만 SUCCEEDED
        List<SpanData> attempts = taskSpansLinkedTo(incident.consumer);
        assertThat(attempts).hasSizeGreaterThanOrEqualTo(2);
        assertThat(attempts).extracting(SpanData::getTraceId).doesNotHaveDuplicates();
        assertThat(attempts.subList(0, attempts.size() - 1)).allSatisfy(span -> {
            assertThat(span.getAttributes().get(OUTCOME)).isEqualTo("FAILED");
            assertThat(span.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
        });
        SpanData retried = attempts.getLast();
        assertThat(retried.getAttributes().get(OUTCOME)).isEqualTo("SUCCEEDED");
        assertThat(retried.getAttributes().get(RESULT_CODE)).isEqualTo("RESCHEDULE_REQUIRED");
        assertThat(retried.getStatus().getStatusCode()).isNotEqualTo(StatusCode.ERROR);
        // 시도 수 = 최초 1번 + FAILED 재선점 횟수(retry_count)
        assertThat(retryCount(taskId)).isEqualTo(attempts.size() - 1);
        assertThat(blockedHistories(booking)).isEqualTo(1);
        assertThat(notifications(booking)).isPositive();
        assertNoSensitiveData();
    }

    @Test
    @DisplayName("PROCESSING으로 멈춘 작업(잠금 만료)은 재선점되어 처리되고 같은 장애를 Link")
    void expiredProcessingIsReclaimed() {
        Booking booking = booking(true);
        Sent sent = sendDowntime(booking.equipmentId);
        Incident incident = awaitIncident(sent, 1);
        UUID taskId = incident.taskIds.getFirst();
        LocalDateTime past = LocalDateTime.now().minusMinutes(10).truncatedTo(ChronoUnit.MICROS);
        jdbcTemplate.update("update p_incident_referrals set processing_status = 'PROCESSING', locked_until = ? where id = ?",
                past, taskId);

        allow(incident.taskIds);
        awaitTaskStatus(taskId, "SUCCEEDED");

        SpanData task = taskSpanLinkedTo(incident.consumer);
        assertThat(task.getAttributes().get(OUTCOME)).isEqualTo("SUCCEEDED");
        assertThat(reservationStatus(booking)).isEqualTo("BLOCKED");
    }

    @Test
    @DisplayName("fencing 실패(markSucceeded 0건): T2 롤백(예약·의뢰·이력·알림 변경 없음), span은 LEASE_LOST·ERROR 아님")
    void leaseLostRollsBack() {
        Booking booking = booking(true);
        Sent sent = sendDowntime(booking.equipmentId);
        Incident incident = awaitIncident(sent, 1);
        UUID taskId = incident.taskIds.getFirst();
        LocalDateTime otherWorkersLease = LocalDateTime.now().plusHours(1).truncatedTo(ChronoUnit.MICROS);
        AtomicBoolean stolen = new AtomicBoolean();
        // 처리 도중 다른 작업자가 잠금을 가져간 상황: markSucceeded 직전에 다른 커넥션으로 locked_until을 바꾼다
        doAnswer(invocation -> {
            if (taskId.equals(invocation.getArgument(0)) && stolen.compareAndSet(false, true)) {
                jdbcTemplate.update("update p_incident_referrals set locked_until = ? where id = ?", otherWorkersLease, taskId);
            }
            return real(invocation);
        }).when(incidentReferralRepository).markSucceeded(any(), any(), anyString(), any());

        allow(incident.taskIds);
        await().atMost(WAIT).until(() -> !taskSpansLinkedTo(incident.consumer).isEmpty());
        allowedTasks.clear();

        SpanData task = taskSpanLinkedTo(incident.consumer);
        assertThat(task.getAttributes().get(OUTCOME)).isEqualTo("LEASE_LOST");
        assertThat(task.getAttributes().get(RESULT_CODE)).isNull();
        assertThat(task.getStatus().getStatusCode()).isNotEqualTo(StatusCode.ERROR);
        assertThat(taskStatus(taskId)).isEqualTo("PROCESSING");
        assertThat(reservationStatus(booking)).isEqualTo("CONFIRMED");
        assertThat(referralStatus(booking)).isEqualTo("CONFIRMED");
        assertThat(blockedHistories(booking)).isZero();
        assertThat(notifications(booking)).isZero();
    }

    @Test
    @DisplayName("뒤늦게 확정된 예약(SlotBooked 경로)으로 생긴 작업도 최초 장애 소비 span을 Link (확정 trace는 Link하지 않음)")
    void lateConfirmedReservationLinksOriginalIncident() {
        UUID equipmentId = UUID.randomUUID();
        equipmentIds.add(equipmentId);
        Sent sent = sendDowntime(equipmentId);
        Incident incident = awaitIncident(sent, 0);
        Booking late = bookingOn(equipmentId, true);

        Span slotBooked = tracer.nextSpan().name("slot-results process").start();
        try (Tracer.SpanInScope ignored = tracer.withSpan(slotBooked)) {
            new TransactionTemplate(transactionManager).executeWithoutResult(status ->
                    equipmentIncidentService.linkConfirmedReservation(late.reservationId, late.referralId, equipmentId,
                            late.startTime, late.endTime));
        } finally {
            slotBooked.end();
        }
        List<UUID> tasks = taskIds(incident.incidentId);
        assertThat(tasks).hasSize(1);

        allow(tasks);
        awaitTaskStatus(tasks.getFirst(), "SUCCEEDED");

        SpanData task = taskSpanLinkedTo(incident.consumer);
        assertThat(task.getLinks()).singleElement()
                .satisfies(link -> assertThat(link.getSpanContext().getTraceId()).isNotEqualTo(slotBooked.context().traceId()));
        assertThat(reservationStatus(late)).isEqualTo("BLOCKED");
    }

    @Test
    @DisplayName("일부 작업 생성 실패 → Kafka 재시도로 나머지 생성: 장애 context는 첫 시도 소비 span 그대로, 두 작업 모두 그것을 Link")
    void partialCreationFailureThenRetry() {
        UUID equipmentId = UUID.randomUUID();
        equipmentIds.add(equipmentId);
        Booking first = bookingOn(equipmentId, true);
        Booking second = bookingOn(equipmentId, true);
        AtomicBoolean failed = new AtomicBoolean();
        doAnswer(invocation -> {
            IncidentReferral task = invocation.getArgument(0);
            if (second.reservationId.equals(task.getReservationId()) && failed.compareAndSet(false, true)) {
                throw new IllegalStateException("가상 작업 생성 실패");
            }
            return real(invocation);
        }).when(incidentReferralRepository).saveAndFlush(any(IncidentReferral.class));
        Sent sent = sendDowntime(equipmentId);

        Incident incident = awaitIncident(sent, 2);

        List<SpanData> attempts = consumerSpans(sent);
        assertThat(attempts).hasSizeGreaterThanOrEqualTo(2);
        assertThat(attempts.getFirst().getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
        assertThat(incident.consumer.getSpanId()).isEqualTo(attempts.getFirst().getSpanId());

        allow(incident.taskIds);
        incident.taskIds.forEach(taskId -> awaitTaskStatus(taskId, "SUCCEEDED"));
        await().atMost(WAIT).until(() -> taskSpansLinkedTo(incident.consumer).size() == 2);
        assertThat(taskSpansLinkedTo(incident.consumer))
                .allSatisfy(span -> assertThat(span.getAttributes().get(OUTCOME)).isEqualTo("SUCCEEDED"));
    }

    @Test
    @DisplayName("기존 NULL context 장애(이전 버전이 저장)의 작업은 Link 없이 정상 처리된다")
    void legacyNullContext() {
        Booking booking = booking(true);
        UUID incidentId = UUID.randomUUID();
        LocalDateTime start = booking.startTime.minusHours(1);
        jdbcTemplate.update("""
                insert into p_equipment_incidents (id, source_event_id, equipment_id, institution_id, reason, status,
                  occurred_at, start_at, end_at, retry_count, created_at, updated_at)
                values (?, ?, ?, ?, '가상 장애 사유', 'OCCURRED', ?, ?, ?, 0, now(), now())
                """, incidentId, UUID.randomUUID(), booking.equipmentId, UUID.randomUUID(), start, start, start.plusHours(3));
        equipmentIncidentService.createPendingReferrals(incidentId);
        List<UUID> tasks = taskIds(incidentId);
        assertThat(tasks).hasSize(1);

        allow(tasks);
        awaitTaskStatus(tasks.getFirst(), "SUCCEEDED");

        await().atMost(WAIT).until(() -> spanExporter.getFinishedSpanItems().stream()
                .anyMatch(span -> span.getName().equals(TASK_SPAN) && span.getLinks().isEmpty()));
        List<SpanData> unlinked = spanExporter.getFinishedSpanItems().stream()
                .filter(span -> span.getName().equals(TASK_SPAN) && span.getLinks().isEmpty()).toList();
        assertThat(unlinked).anySatisfy(span -> assertThat(span.getAttributes().get(OUTCOME)).isEqualTo("SUCCEEDED"));
        assertThat(reservationStatus(booking)).isEqualTo("BLOCKED");
    }

    @Test
    @DisplayName("유휴: 스케줄러는 계속 돌지만 작업 span과 trace context 조회가 생기지 않는다")
    void idleCreatesNoTaskSpanAndNoContextQuery() throws InterruptedException {
        // 앞 테스트의 span이 일괄 내보내기로 늦게 도착할 수 있으므로 구간 시작 시각 이후에 시작한 span만 본다
        TimeUnit.MILLISECONDS.sleep(6_000);
        clearInvocations(incidentReferralRepository);
        long windowStart = TimeUnit.MILLISECONDS.toNanos(System.currentTimeMillis());

        TimeUnit.MILLISECONDS.sleep(2_000);

        verify(incidentReferralRepository, atLeastOnce()).findReadyTaskIds(any(), any(), any(), any(), any());
        verify(incidentReferralRepository, never()).findIncidentTraceParents(anyCollection());
        await().atMost(WAIT).until(() -> spanExporter.getFinishedSpanItems().stream()
                .anyMatch(span -> span.getStartEpochNanos() >= windowStart && isRoot(span)
                        && span.getName().contains("processReadyTasks")));
        List<SpanData> inWindow = spanExporter.getFinishedSpanItems().stream()
                .filter(span -> span.getStartEpochNanos() >= windowStart).toList();
        assertThat(inWindow).noneMatch(span -> span.getName().equals(TASK_SPAN));
        // 유휴 회차의 스케줄러 span은 자식이 없는 단독 루트다 (기존과 같음)
        assertThat(inWindow).filteredOn(span -> span.getName().contains("processReadyTasks"))
                .allSatisfy(span -> assertThat(isRoot(span)).isTrue());
    }

    // ------------------------------------------------------------------ span 조회·검증

    private record Incident(UUID incidentId, SpanData consumer, List<UUID> taskIds) {
    }

    // 장애 행의 trace_parent = 이 메시지의 소비 span (부모는 보낸 traceparent의 span)
    private Incident awaitIncident(Sent sent, int expectedTasks) {
        await().atMost(WAIT).until(() -> incidentIdOf(sent.eventId) != null
                && taskIds(incidentIdOf(sent.eventId)).size() == expectedTasks
                && !consumerSpans(sent).isEmpty());
        UUID incidentId = incidentIdOf(sent.eventId);
        String stored = jdbcTemplate.queryForObject("select trace_parent from p_equipment_incidents where id = ?",
                String.class, incidentId);
        SpanData consumer = consumerSpans(sent).stream()
                .filter(span -> stored != null && stored.startsWith("00-" + span.getTraceId() + "-" + span.getSpanId() + "-"))
                .findFirst().orElseThrow(() -> new AssertionError("trace_parent가 소비 span을 가리키지 않음: " + stored));
        assertThat(consumer.getParentSpanId()).isEqualTo(sent.parentSpanId);
        return new Incident(incidentId, consumer, taskIds(incidentId));
    }

    private List<SpanData> consumerSpans(Sent sent) {
        return spanExporter.getFinishedSpanItems().stream()
                .filter(span -> span.getTraceId().equals(sent.traceId) && span.getName().equals(CONSUMER_SPAN))
                .sorted(Comparator.comparingLong(SpanData::getStartEpochNanos)).toList();
    }

    private List<SpanData> taskSpansLinkedTo(SpanData consumer) {
        return spanExporter.getFinishedSpanItems().stream()
                .filter(span -> span.getName().equals(TASK_SPAN))
                .filter(span -> span.getLinks().stream().anyMatch(link -> linksTo(link, consumer)))
                .sorted(Comparator.comparingLong(SpanData::getStartEpochNanos)).toList();
    }

    private SpanData taskSpanLinkedTo(SpanData consumer) {
        await().atMost(WAIT).until(() -> !taskSpansLinkedTo(consumer).isEmpty());
        List<SpanData> spans = taskSpansLinkedTo(consumer);
        SpanData task = spans.getFirst();
        assertThat(task.getLinks()).singleElement().satisfies(link -> assertThat(linksTo(link, consumer)).isTrue());
        assertThat(task.getTraceId()).isNotEqualTo(consumer.getTraceId());
        assertThat(schedulerSpanOf(task)).isNotNull();
        return task;
    }

    private static boolean linksTo(LinkData link, SpanData consumer) {
        return link.getSpanContext().getTraceId().equals(consumer.getTraceId())
                && link.getSpanContext().getSpanId().equals(consumer.getSpanId());
    }

    // 작업 span의 부모 = 실제 @Scheduled observation이 연 루트 span
    private SpanData schedulerSpanOf(SpanData task) {
        await().atMost(WAIT).until(() -> spanById(task.getTraceId(), task.getParentSpanId()) != null);
        SpanData parent = spanById(task.getTraceId(), task.getParentSpanId());
        assertThat(parent.getName()).contains("processReadyTasks");
        assertThat(isRoot(parent)).isTrue();
        return parent;
    }

    private SpanData spanById(String traceId, String spanId) {
        return spanExporter.getFinishedSpanItems().stream()
                .filter(span -> span.getTraceId().equals(traceId) && span.getSpanId().equals(spanId))
                .findFirst().orElse(null);
    }

    private static boolean isRoot(SpanData span) {
        return !SpanId.isValid(span.getParentSpanId());
    }

    // 새 span(작업·스케줄러)의 속성·이벤트·상태 설명에 ID·가상환자 표식이 없어야 한다. 전체 span에도 표식이 없어야 한다
    private void assertNoSensitiveData() {
        for (SpanData span : spanExporter.getFinishedSpanItems()) {
            List<String> values = new ArrayList<>();
            span.getAttributes().forEach((key, value) -> values.add(String.valueOf(value)));
            values.add(span.getStatus().getDescription());
            for (EventData event : span.getEvents()) {
                event.getAttributes().forEach((key, value) -> values.add(String.valueOf(value)));
            }
            assertThat(values).as("span %s", span.getName()).noneMatch(value -> value.contains(MARKER));
            if (span.getName().equals(TASK_SPAN) || span.getName().contains("processReadyTasks")) {
                assertThat(values).as("span %s", span.getName()).noneMatch(value -> UUID_PATTERN.matcher(value).find());
            }
        }
    }

    // 검증 증빙: 장애 trace와 작업 span(Link 포함)을 남긴다 (ID는 앞 8자리)
    private void printTraces(TestInfo testInfo) {
        StringBuilder out = new StringBuilder("\n[incident-trace] ").append(testInfo.getDisplayName()).append('\n');
        List<SpanData> spans = spanExporter.getFinishedSpanItems().stream()
                .filter(span -> sentTraceIds.contains(span.getTraceId()) || span.getName().equals(TASK_SPAN))
                .sorted(Comparator.comparingLong(SpanData::getStartEpochNanos)).toList();
        for (SpanData span : spans) {
            String links = span.getLinks().stream()
                    .map(link -> link.getSpanContext().getTraceId().substring(0, 8) + "/" + link.getSpanContext().getSpanId().substring(0, 8))
                    .toList().toString();
            out.append(String.format("  %-22s trace=%s span=%s parent=%s status=%s links=%s attrs=%s%n",
                    span.getName(), span.getTraceId().substring(0, 8), span.getSpanId().substring(0, 8),
                    span.getParentSpanId().substring(0, 8), span.getStatus().getStatusCode(), links,
                    span.getName().equals(TASK_SPAN) ? span.getAttributes().asMap() : "-"));
        }
        System.out.print(out);
        sentTraceIds.clear();
    }

    // ------------------------------------------------------------------ 데이터

    private record Booking(UUID referralId, UUID reservationId, UUID equipmentId, LocalDateTime startTime, LocalDateTime endTime) {
    }

    private Booking booking(boolean referralConfirmed) {
        UUID equipmentId = UUID.randomUUID();
        equipmentIds.add(equipmentId);
        return bookingOn(equipmentId, referralConfirmed);
    }

    // 예약 CONFIRMED + (의뢰 CONFIRMED 또는 PENDING). 운영의 예약 확정 Saga 대신 도메인 메서드로 만든다 (가상 데이터)
    private Booking bookingOn(UUID equipmentId, boolean referralConfirmed) {
        LocalDateTime start = LocalDateTime.now().plusDays(3).withHour(10).withMinute(0).withSecond(0).withNano(0);
        LocalDateTime end = start.plusHours(1);
        Booking booking = new TransactionTemplate(transactionManager).execute(status -> {
            Referral referral = referralRepository.save(Referral.create(UUID.randomUUID(), UUID.randomUUID(),
                    UUID.randomUUID(), MARKER, UUID.randomUUID()));
            Reservation reservation = Reservation.create(referral, 1, UUID.randomUUID(), UUID.randomUUID(), equipmentId,
                    start, start, end);
            reservation.hold();
            reservation.confirm();
            reservationRepository.save(reservation);
            referral.assignReservation(reservation.getId());
            if (referralConfirmed) {
                referral.confirm();
            }
            return new Booking(referral.getId(), reservation.getId(), equipmentId, start, end);
        });
        referralIds.add(booking.referralId);
        return booking;
    }

    private void confirmReferral(Booking booking) {
        new TransactionTemplate(transactionManager).executeWithoutResult(status ->
                referralRepository.findById(booking.referralId).orElseThrow().confirm());
    }

    @SafeVarargs
    private void allow(List<UUID>... tasks) {
        for (List<UUID> list : tasks) {
            allowedTasks.addAll(list);
        }
    }

    private UUID incidentIdOf(UUID sourceEventId) {
        List<UUID> ids = jdbcTemplate.queryForList("select id from p_equipment_incidents where source_event_id = ?",
                UUID.class, sourceEventId);
        return ids.isEmpty() ? null : ids.getFirst();
    }

    private List<UUID> taskIds(UUID incidentId) {
        return jdbcTemplate.queryForList("select id from p_incident_referrals where incident_id = ? order by created_at, id",
                UUID.class, incidentId);
    }

    private void awaitTaskStatus(UUID taskId, String status) {
        await().atMost(WAIT).until(() -> status.equals(taskStatus(taskId)));
    }

    private String taskStatus(UUID taskId) {
        return jdbcTemplate.queryForObject("select processing_status from p_incident_referrals where id = ?", String.class, taskId);
    }

    private String resultCode(UUID taskId) {
        return jdbcTemplate.queryForObject("select result_code from p_incident_referrals where id = ?", String.class, taskId);
    }

    private String lastError(UUID taskId) {
        return jdbcTemplate.queryForObject("select last_error from p_incident_referrals where id = ?", String.class, taskId);
    }

    private int retryCount(UUID taskId) {
        Integer value = jdbcTemplate.queryForObject("select retry_count from p_incident_referrals where id = ?", Integer.class, taskId);
        return value == null ? -1 : value;
    }

    private String reservationStatus(Booking booking) {
        return jdbcTemplate.queryForObject("select reservation_status from p_reservations where id = ?", String.class,
                booking.reservationId);
    }

    private String referralStatus(Booking booking) {
        return jdbcTemplate.queryForObject("select referral_status from p_referrals where id = ?", String.class, booking.referralId);
    }

    private long blockedHistories(Booking booking) {
        Long value = jdbcTemplate.queryForObject(
                "select count(*) from p_referral_histories where referral_id = ? and reason = 'RESERVATION_BLOCKED'",
                Long.class, booking.referralId);
        return value == null ? 0 : value;
    }

    private long notifications(Booking booking) {
        Long value = jdbcTemplate.queryForObject("select count(*) from p_notifications where referral_id = ?", Long.class,
                booking.referralId);
        return value == null ? 0 : value;
    }

    // Spring Data 저장소(JDK 프록시)의 spy는 callRealMethod를 쓸 수 없다. spy의 기본 응답(실제 저장소로 위임)을 그대로 쓴다
    private static Object real(InvocationOnMock invocation) throws Throwable {
        return Mockito.mockingDetails(invocation.getMock()).getMockCreationSettings().getDefaultAnswer().answer(invocation);
    }

    private static Map<String, String> mdc(String label) {
        return Map.of("label", label,
                "traceId", String.valueOf(MDC.get("traceId")),
                "spanId", String.valueOf(MDC.get("spanId")));
    }

    // ------------------------------------------------------------------ 발행

    private record Sent(String traceId, String parentSpanId, UUID eventId) {
    }

    // slot의 Outbox 발행 span을 흉내 낸 고유 traceparent를 싣는다 (형식은 slot EquipmentDowntimeStarted와 같음: key = equipmentId)
    private Sent sendDowntime(UUID equipmentId) {
        UUID eventId = UUID.randomUUID();
        String traceId = randomHex(32);
        String parentSpanId = randomHex(16);
        sentTraceIds.add(traceId);
        LocalDateTime start = LocalDateTime.now().plusDays(3).withHour(9).withMinute(0).withSecond(0).withNano(0);
        String payload = """
                {"eventId":"%s","eventType":"EquipmentDowntimeStarted","occurredAt":"%s","equipmentId":"%s",\
                "institutionId":"%s","reason":"가상 장비 점검","startAt":"%s","endAt":"%s"}
                """.formatted(eventId, start.minusDays(3), equipmentId, UUID.randomUUID(), start, start.plusHours(3)).strip();
        ProducerRecord<String, String> record = new ProducerRecord<>(TOPIC, equipmentId.toString(), payload);
        record.headers().add("eventId", eventId.toString().getBytes(StandardCharsets.UTF_8));
        record.headers().add("eventType", "EquipmentDowntimeStarted".getBytes(StandardCharsets.UTF_8));
        record.headers().add("traceparent", ("00-" + traceId + "-" + parentSpanId + "-01").getBytes(StandardCharsets.UTF_8));
        try (KafkaProducer<String, String> producer = new KafkaProducer<>(Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class))) {
            producer.send(record).get(10, TimeUnit.SECONDS);
            return new Sent(traceId, parentSpanId, eventId);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String randomHex(int length) {
        return (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", "").substring(0, length);
    }
}
