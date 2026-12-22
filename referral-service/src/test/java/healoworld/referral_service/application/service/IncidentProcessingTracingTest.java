package healoworld.referral_service.application.service;

import healoworld.referral_service.application.service.IncidentProcessingService.Outcome;
import healoworld.referral_service.domain.entity.EquipmentIncident;
import healoworld.referral_service.domain.entity.IncidentReferral;
import healoworld.referral_service.domain.entity.Referral;
import healoworld.referral_service.domain.entity.Reservation;
import healoworld.referral_service.domain.enums.ReferralStatus;
import healoworld.referral_service.domain.enums.ReservationStatus;
import healoworld.referral_service.infrastructure.repository.ExaminationRepository;
import healoworld.referral_service.infrastructure.repository.IncidentAffectedReferralRepository;
import healoworld.referral_service.infrastructure.repository.IncidentReferralRepository;
import healoworld.referral_service.infrastructure.repository.IncidentReservationRepository;
import healoworld.referral_service.infrastructure.repository.ReferralHistoryRepository;
import healoworld.referral_service.infrastructure.repository.ReferralRepository;
import healoworld.referral_service.support.DomainFixtures;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.otel.bridge.OtelCurrentTraceContext;
import io.micrometer.tracing.otel.bridge.OtelTracer;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.EventData;
import io.opentelemetry.sdk.trace.data.LinkData;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * 장애 후속 처리 작업 span("incident task process")을 운영과 같은 OpenTelemetry 구현(OtelTracer 브리지 + SDK)으로 확인한다.
 * <p>
 * - DB·트랜잭션은 mock이다 (업무 동작 자체는 IncidentProcessingServiceTest가 검증한다)
 * - 실제 @Scheduled·Kafka·PostgreSQL에서의 연결은 IncidentProcessingScheduledTracingIntegrationTest가 본다
 * - 가상 데이터만 쓴다. 민감 정보 표식(MARKER)과 ID가 span에 남지 않는지 함께 본다
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class IncidentProcessingTracingTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 11, 2, 14, 0, 0, 123_456_789);
    private static final LocalDateTime CLAIMED_AT = NOW.truncatedTo(ChronoUnit.MICROS);
    private static final LocalDateTime LOCKED_UNTIL = CLAIMED_AT.plusMinutes(5);
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private static final Clock CLOCK = Clock.fixed(NOW.atZone(SEOUL).toInstant(), SEOUL);

    private static final String INCIDENT_TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String INCIDENT_SPAN_ID = "00f067aa0ba902b7";
    private static final String INCIDENT_TRACE_PARENT = "00-" + INCIDENT_TRACE_ID + "-" + INCIDENT_SPAN_ID + "-01";
    private static final String MARKER = "가상환자STEP4표식";
    private static final Pattern UUID_PATTERN =
            Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    private static final AttributeKey<String> OUTCOME = AttributeKey.stringKey(IncidentTaskTracing.OUTCOME_TAG);
    private static final AttributeKey<String> RESULT_CODE = AttributeKey.stringKey(IncidentTaskTracing.RESULT_CODE_TAG);
    private static final AttributeKey<String> FAILURE_KIND = AttributeKey.stringKey(IncidentTaskTracing.FAILURE_KIND_TAG);
    private static final AttributeKey<String> EXCEPTION_TYPE = AttributeKey.stringKey("exception.type");
    private static final AttributeKey<String> EXCEPTION_MESSAGE = AttributeKey.stringKey("exception.message");

    @Mock private IncidentReferralRepository incidentReferralRepository;
    @Mock private IncidentAffectedReferralRepository incidentAffectedReferralRepository;
    @Mock private IncidentReservationRepository incidentReservationRepository;
    @Mock private PlatformTransactionManager transactionManager;
    @Mock private ExaminationRepository examinationRepository;
    @Mock private ReferralHistoryRepository referralHistoryRepository;
    @Mock private ReferralRepository referralRepository;
    @Mock private NotificationService notificationService;

    private SdkTracerProvider tracerProvider;
    private InMemorySpanExporter spanExporter;
    private Tracer tracer;

    private final UUID taskId = UUID.randomUUID();
    private Referral referral;
    private Reservation reservation;

    @BeforeEach
    void setUp() {
        spanExporter = InMemorySpanExporter.create();
        tracerProvider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(spanExporter)).build();
        tracer = new OtelTracer(tracerProvider.get("test"), new OtelCurrentTraceContext(), event -> { });
    }

    @AfterEach
    void tearDown() {
        tracerProvider.close();
    }

    private IncidentProcessingService service(Tracer tracer) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        if (tracer != null) {
            beans.addBean("tracer", tracer);
        }
        return new IncidentProcessingService(incidentReferralRepository, incidentAffectedReferralRepository,
                incidentReservationRepository, notificationService, examinationRepository,
                new ReferralHistoryService(referralHistoryRepository, referralRepository), transactionManager,
                Duration.ofMinutes(5), Duration.ofMinutes(1), CLOCK, beans.getBeanProvider(Tracer.class));
    }

    // ── 준비 ──

    private void givenClaim(int claimed) {
        given(incidentReferralRepository.claim(taskId, CLAIMED_AT, LOCKED_UNTIL)).willReturn(claimed);
    }

    // 확정된 의뢰·예약 (가상환자 표식 포함), 선점 성공, 잠금 행 조회까지 준비한다
    private void givenClaimedTask(ReferralStatus referralStatus, ReservationStatus reservationStatus) {
        referral = DomainFixtures.referralIn(referralStatus, UUID.randomUUID());
        ReflectionTestUtils.setField(referral, "patientName", MARKER);
        reservation = DomainFixtures.reservationIn(reservationStatus, referral);
        ReflectionTestUtils.setField(referral, "currentReservationId", reservation.getId());
        EquipmentIncident incident = EquipmentIncident.occur(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                MARKER, NOW, NOW, NOW.plusHours(2));
        givenClaim(1);
        given(incidentReferralRepository.findById(taskId))
                .willReturn(Optional.of(IncidentReferral.pending(incident, referral.getId(), reservation.getId())));
        given(incidentAffectedReferralRepository.findByIdForUpdate(referral.getId())).willReturn(Optional.of(referral));
        given(incidentReservationRepository.findByIdForUpdate(reservation.getId())).willReturn(Optional.of(reservation));
    }

    private void givenMarkSucceeded(int updated) {
        given(incidentReferralRepository.markSucceeded(eq(taskId), eq(LOCKED_UNTIL), anyString(), any())).willReturn(updated);
    }

    private void givenMarkFailed(int updated) {
        given(incidentReferralRepository.markFailed(eq(taskId), eq(LOCKED_UNTIL), anyString(), any(), any())).willReturn(updated);
    }

    // 스케줄러 실행 span 안에서 처리한다 (운영: @Scheduled observation이 연 span)
    private Outcome processInScheduler(IncidentProcessingService service, String traceParent, Span scheduler) {
        try (Tracer.SpanInScope ignored = tracer.withSpan(scheduler)) {
            Outcome outcome = service.processWithTraceLink(taskId, traceParent);
            // 작업 span 범위를 닫은 뒤 스케줄러 span으로 돌아온다
            assertThat(tracer.currentSpan()).isEqualTo(scheduler);
            return outcome;
        }
    }

    private Span schedulerSpan() {
        return tracer.nextSpan().name("task incidentProcessingScheduler.processReadyTasks").start();
    }

    private List<SpanData> taskSpans() {
        return spanExporter.getFinishedSpanItems().stream()
                .filter(span -> span.getName().equals(IncidentTaskTracing.SPAN_NAME)).toList();
    }

    private SpanData onlyTaskSpan() {
        assertThat(taskSpans()).hasSize(1);
        return taskSpans().getFirst();
    }

    // ── 부모·Link·범위 ──

    @Test
    @DisplayName("선점 성공: 작업 span 1개, 부모는 스케줄러 span, Link는 장애 traceparent 1개(부모 아님). T2 동안 현재 span은 작업 span")
    void childOfSchedulerAndLinkedToIncident() {
        givenClaimedTask(ReferralStatus.CONFIRMED, ReservationStatus.CONFIRMED);
        givenMarkSucceeded(1);
        AtomicReference<Span> currentDuringT2 = new AtomicReference<>();
        doAnswer(invocation -> {
            currentDuringT2.set(tracer.currentSpan());
            return null;
        }).when(notificationService).createRescheduleRequired(any(), any());
        Span scheduler = schedulerSpan();

        Outcome outcome;
        try {
            outcome = processInScheduler(service(tracer), INCIDENT_TRACE_PARENT, scheduler);
        } finally {
            scheduler.end();
        }

        assertThat(outcome).isEqualTo(Outcome.SUCCEEDED);
        SpanData task = onlyTaskSpan();
        assertThat(task.getTraceId()).isEqualTo(scheduler.context().traceId()).isNotEqualTo(INCIDENT_TRACE_ID);
        assertThat(task.getParentSpanId()).isEqualTo(scheduler.context().spanId());
        assertThat(task.getLinks()).singleElement().satisfies(link -> {
            assertThat(link.getSpanContext().getTraceId()).isEqualTo(INCIDENT_TRACE_ID);
            assertThat(link.getSpanContext().getSpanId()).isEqualTo(INCIDENT_SPAN_ID);
            assertThat(link.getSpanContext().isSampled()).isTrue();
        });
        assertThat(currentDuringT2.get()).isNotNull();
        assertThat(currentDuringT2.get().context().spanId()).isEqualTo(task.getSpanId());
        assertThat(task.hasEnded()).isTrue();
    }

    @Test
    @DisplayName("샘플링되지 않은 장애 context(flags 00)도 Link로 잇고 sampled=false를 유지한다")
    void unsampledIncidentContextIsLinked() {
        givenClaimedTask(ReferralStatus.CONFIRMED, ReservationStatus.CONFIRMED);
        givenMarkSucceeded(1);
        Span scheduler = schedulerSpan();
        try {
            processInScheduler(service(tracer), "00-" + INCIDENT_TRACE_ID + "-" + INCIDENT_SPAN_ID + "-00", scheduler);
        } finally {
            scheduler.end();
        }

        assertThat(onlyTaskSpan().getLinks()).singleElement()
                .satisfies(link -> assertThat(link.getSpanContext().isSampled()).isFalse());
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "garbage", "00-00000000000000000000000000000000-00f067aa0ba902b7-01",
            "00-4BF92F3577B34DA6A3CE929D0E0E4736-00f067aa0ba902b7-01"})
    @DisplayName("장애 context가 없거나(기존 NULL 행) 무효면 Link 없이 같은 결과로 처리한다")
    void missingOrInvalidContextHasNoLink(String traceParent) {
        givenClaimedTask(ReferralStatus.CONFIRMED, ReservationStatus.CONFIRMED);
        givenMarkSucceeded(1);
        Span scheduler = schedulerSpan();
        Outcome outcome;
        try {
            outcome = processInScheduler(service(tracer), traceParent, scheduler);
        } finally {
            scheduler.end();
        }

        assertThat(outcome).isEqualTo(Outcome.SUCCEEDED);
        SpanData task = onlyTaskSpan();
        assertThat(task.getLinks()).isEmpty();
        assertThat(task.getParentSpanId()).isEqualTo(scheduler.context().spanId());
        assertThat(task.getAttributes().get(OUTCOME)).isEqualTo("SUCCEEDED");
    }

    @Test
    @DisplayName("NOT_CLAIMED: 작업 span을 만들지 않는다")
    void notClaimedCreatesNoSpan() {
        givenClaim(0);
        Span scheduler = schedulerSpan();
        Outcome outcome;
        try {
            outcome = processInScheduler(service(tracer), INCIDENT_TRACE_PARENT, scheduler);
        } finally {
            scheduler.end();
        }

        assertThat(outcome).isEqualTo(Outcome.NOT_CLAIMED);
        assertThat(taskSpans()).isEmpty();
    }

    // ── 결과별 상태·속성 ──

    @Test
    @DisplayName("SUCCEEDED(RESCHEDULE_REQUIRED): outcome·result_code만, ERROR 아님, failure_kind 없음")
    void succeededRescheduleRequired() {
        givenClaimedTask(ReferralStatus.CONFIRMED, ReservationStatus.CONFIRMED);
        givenMarkSucceeded(1);

        assertThat(processWithScheduler()).isEqualTo(Outcome.SUCCEEDED);

        SpanData task = onlyTaskSpan();
        assertThat(task.getAttributes().asMap()).hasSize(2);
        assertThat(task.getAttributes().get(OUTCOME)).isEqualTo("SUCCEEDED");
        assertThat(task.getAttributes().get(RESULT_CODE)).isEqualTo(IncidentProcessingService.RESCHEDULE_REQUIRED);
        assertThat(task.getStatus().getStatusCode()).isNotEqualTo(StatusCode.ERROR);
        assertThat(task.getEvents()).isEmpty();
        assertNoSensitiveData();
    }

    @Test
    @DisplayName("SUCCEEDED(SKIPPED_CANCELED): 건너뛴 결과도 SUCCEEDED + 실제 결과 코드")
    void succeededSkipped() {
        givenClaimedTask(ReferralStatus.CANCELED, ReservationStatus.CONFIRMED);
        givenMarkSucceeded(1);

        assertThat(processWithScheduler()).isEqualTo(Outcome.SUCCEEDED);

        SpanData task = onlyTaskSpan();
        assertThat(task.getAttributes().get(OUTCOME)).isEqualTo("SUCCEEDED");
        assertThat(task.getAttributes().get(RESULT_CODE)).isEqualTo(IncidentProcessingService.SKIPPED_CANCELED);
        assertThat(task.getStatus().getStatusCode()).isNotEqualTo(StatusCode.ERROR);
    }

    @Test
    @DisplayName("FAILED(업무 분류 RETRYABLE): T3 기록 후 ERROR, failure_kind, 고정 문구의 합성 예외만 기록 (원본 메시지·ID 없음)")
    void failedProcessingFailure() {
        givenClaimedTask(ReferralStatus.PENDING, ReservationStatus.CONFIRMED);
        givenMarkFailed(1);

        assertThat(processWithScheduler()).isEqualTo(Outcome.FAILED);

        SpanData task = onlyTaskSpan();
        assertThat(task.getAttributes().asMap()).hasSize(2);
        assertThat(task.getAttributes().get(OUTCOME)).isEqualTo("FAILED");
        assertThat(task.getAttributes().get(FAILURE_KIND)).isEqualTo("RETRYABLE");
        assertThat(task.getAttributes().get(RESULT_CODE)).isNull();
        assertSyntheticError(task, IncidentTaskTracing.FAILED_DESCRIPTION);
        assertNoSensitiveData();
    }

    @Test
    @DisplayName("FAILED(DATA_INCONSISTENCY): 메시지에 의뢰 ID가 있는 업무 실패도 span에는 분류만 남는다")
    void failedDataInconsistency() {
        givenClaimedTask(ReferralStatus.CONFIRMED, ReservationStatus.CONFIRMED);
        given(incidentAffectedReferralRepository.findByIdForUpdate(referral.getId())).willReturn(Optional.empty());
        givenMarkFailed(1);

        assertThat(processWithScheduler()).isEqualTo(Outcome.FAILED);

        SpanData task = onlyTaskSpan();
        assertThat(task.getAttributes().get(FAILURE_KIND)).isEqualTo("DATA_INCONSISTENCY");
        assertSyntheticError(task, IncidentTaskTracing.FAILED_DESCRIPTION);
        assertNoSensitiveData();
    }

    @Test
    @DisplayName("FAILED(UNDECIDED_STATE)")
    void failedUndecided() {
        givenClaimedTask(ReferralStatus.CONFIRMED, ReservationStatus.BLOCKED);
        givenMarkFailed(1);

        assertThat(processWithScheduler()).isEqualTo(Outcome.FAILED);

        assertThat(onlyTaskSpan().getAttributes().get(FAILURE_KIND)).isEqualTo("UNDECIDED_STATE");
    }

    @Test
    @DisplayName("FAILED(예상하지 못한 DB 오류): 행 값(가상환자 표식)이 담긴 예외 메시지도 span에 남지 않고 RETRYABLE로 분류")
    void failedUnexpectedDbErrorDoesNotLeak() {
        givenClaimedTask(ReferralStatus.CONFIRMED, ReservationStatus.CONFIRMED);
        doThrow(new DataIntegrityViolationException("Failing row contains (" + referral.getId() + ", " + MARKER + ")"))
                .when(notificationService).createRescheduleRequired(any(), any());
        givenMarkFailed(1);

        assertThat(processWithScheduler()).isEqualTo(Outcome.FAILED);

        SpanData task = onlyTaskSpan();
        assertThat(task.getAttributes().get(FAILURE_KIND)).isEqualTo("RETRYABLE");
        assertSyntheticError(task, IncidentTaskTracing.FAILED_DESCRIPTION);
        assertNoSensitiveData();
    }

    @Test
    @DisplayName("LEASE_LOST(markSucceeded 0건 → T2 롤백): outcome만, ERROR 아님, result_code 없음")
    void leaseLostOnSucceed() {
        givenClaimedTask(ReferralStatus.CONFIRMED, ReservationStatus.CONFIRMED);
        givenMarkSucceeded(0);

        assertThat(processWithScheduler()).isEqualTo(Outcome.LEASE_LOST);

        SpanData task = onlyTaskSpan();
        assertThat(task.getAttributes().asMap()).hasSize(1);
        assertThat(task.getAttributes().get(OUTCOME)).isEqualTo("LEASE_LOST");
        assertThat(task.getStatus().getStatusCode()).isNotEqualTo(StatusCode.ERROR);
        then(incidentReferralRepository).should(times(0)).markFailed(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("LEASE_LOST(markFailed 0건 → 다른 작업자 기록 보호): outcome만, ERROR·failure_kind 없음")
    void leaseLostOnFail() {
        givenClaimedTask(ReferralStatus.PENDING, ReservationStatus.CONFIRMED);
        givenMarkFailed(0);

        assertThat(processWithScheduler()).isEqualTo(Outcome.LEASE_LOST);

        SpanData task = onlyTaskSpan();
        assertThat(task.getAttributes().asMap()).hasSize(1);
        assertThat(task.getAttributes().get(OUTCOME)).isEqualTo("LEASE_LOST");
        assertThat(task.getStatus().getStatusCode()).isNotEqualTo(StatusCode.ERROR);
    }

    @Test
    @DisplayName("T3 실패 기록 자체가 예외: 원래 예외를 그대로 던지고, span은 결과 속성 없이 ERROR로 끝난다")
    void unexpectedExceptionInT3() {
        givenClaimedTask(ReferralStatus.PENDING, ReservationStatus.CONFIRMED);
        IllegalStateException dbDown = new IllegalStateException("가상 DB 장애 " + MARKER);
        given(incidentReferralRepository.markFailed(any(), any(), any(), any(), any())).willThrow(dbDown);
        Span scheduler = schedulerSpan();

        try (Tracer.SpanInScope ignored = tracer.withSpan(scheduler)) {
            assertThatThrownBy(() -> service(tracer).processWithTraceLink(taskId, INCIDENT_TRACE_PARENT)).isSameAs(dbDown);
            assertThat(tracer.currentSpan()).isEqualTo(scheduler);
        } finally {
            scheduler.end();
        }

        SpanData task = onlyTaskSpan();
        assertThat(task.getAttributes().asMap()).isEmpty();
        assertSyntheticError(task, IncidentTaskTracing.UNEXPECTED_DESCRIPTION);
        assertNoSensitiveData();
    }

    @Test
    @DisplayName("선점(T1) 예외는 작업 span 전에 발생하므로 작업 span이 없다 (스케줄러 span 범위의 한계)")
    void claimExceptionHasNoTaskSpan() {
        IllegalStateException claimFailure = new IllegalStateException("가상 선점 실패");
        given(incidentReferralRepository.claim(taskId, CLAIMED_AT, LOCKED_UNTIL)).willThrow(claimFailure);

        assertThatThrownBy(() -> service(tracer).processWithTraceLink(taskId, INCIDENT_TRACE_PARENT)).isSameAs(claimFailure);
        assertThat(taskSpans()).isEmpty();
    }

    // ── 계측 실패가 업무에 영향을 주지 않음 ──

    @Test
    @DisplayName("Tracer 빈이 없으면 span 없이 같은 결과, T2는 정확히 1번")
    void noTracer() {
        givenClaimedTask(ReferralStatus.CONFIRMED, ReservationStatus.CONFIRMED);
        givenMarkSucceeded(1);

        assertThat(service(null).processWithTraceLink(taskId, INCIDENT_TRACE_PARENT)).isEqualTo(Outcome.SUCCEEDED);

        assertThat(spanExporter.getFinishedSpanItems()).isEmpty();
        verify(incidentReferralRepository, times(1)).markSucceeded(any(), any(), any(), any());
    }

    @Test
    @DisplayName("span 생성(spanBuilder)이 실패해도 업무는 1번 실행되고 결과가 같다")
    void spanBuilderFailure() {
        givenClaimedTask(ReferralStatus.CONFIRMED, ReservationStatus.CONFIRMED);
        givenMarkSucceeded(1);
        Tracer broken = mock(Tracer.class);
        given(broken.spanBuilder()).willThrow(new IllegalStateException("가상 tracer 오류"));

        assertThat(service(broken).processWithTraceLink(taskId, INCIDENT_TRACE_PARENT)).isEqualTo(Outcome.SUCCEEDED);

        verify(incidentReferralRepository, times(1)).claim(any(), any(), any());
        verify(incidentReferralRepository, times(1)).markSucceeded(any(), any(), any(), any());
        verify(notificationService, times(1)).createRescheduleRequired(any(), any());
    }

    @Test
    @DisplayName("범위 설정(withSpan)이 실패하면 만든 span을 끝내고 업무는 1번 실행한다")
    void withSpanFailure() {
        givenClaimedTask(ReferralStatus.CONFIRMED, ReservationStatus.CONFIRMED);
        givenMarkSucceeded(1);
        Tracer partlyBroken = spy(tracer);
        doThrow(new IllegalStateException("가상 범위 오류")).when(partlyBroken).withSpan(any());

        assertThat(service(partlyBroken).processWithTraceLink(taskId, INCIDENT_TRACE_PARENT)).isEqualTo(Outcome.SUCCEEDED);

        assertThat(onlyTaskSpan().hasEnded()).isTrue();
        verify(incidentReferralRepository, times(1)).markSucceeded(any(), any(), any(), any());
    }

    @Test
    @DisplayName("속성 기록·범위 종료·span 종료가 모두 실패해도 결과는 같고 예외가 새지 않는다")
    void recordingFailures() {
        givenClaimedTask(ReferralStatus.CONFIRMED, ReservationStatus.CONFIRMED);
        givenMarkSucceeded(1);
        Mocks mocks = brokenSpanTracer();

        assertThat(service(mocks.tracer).processWithTraceLink(taskId, INCIDENT_TRACE_PARENT)).isEqualTo(Outcome.SUCCEEDED);

        verify(mocks.scope, times(1)).close();
        verify(mocks.span, times(1)).end();
        verify(incidentReferralRepository, times(1)).markSucceeded(any(), any(), any(), any());
    }

    @Test
    @DisplayName("업무 예외와 계측 예외가 함께 나도 원래 업무 예외가 그대로 전달되고 span은 1번 끝난다")
    void businessAndTracingFailuresTogether() {
        givenClaimedTask(ReferralStatus.PENDING, ReservationStatus.CONFIRMED);
        IllegalStateException dbDown = new IllegalStateException("가상 DB 장애");
        given(incidentReferralRepository.markFailed(any(), any(), any(), any(), any())).willThrow(dbDown);
        Mocks mocks = brokenSpanTracer();

        assertThatThrownBy(() -> service(mocks.tracer).processWithTraceLink(taskId, INCIDENT_TRACE_PARENT)).isSameAs(dbDown);

        verify(mocks.span, times(1)).error(any());
        verify(mocks.scope, times(1)).close();
        verify(mocks.span, times(1)).end();
        verify(incidentReferralRepository, times(1)).markFailed(any(), any(), any(), any(), any());
    }

    // ── 도우미 ──

    private Outcome processWithScheduler() {
        Span scheduler = schedulerSpan();
        try {
            return processInScheduler(service(tracer), INCIDENT_TRACE_PARENT, scheduler);
        } finally {
            scheduler.end();
        }
    }

    private record Mocks(Tracer tracer, Span span, Tracer.SpanInScope scope) {
    }

    // span은 만들어지지만 속성·오류 기록, 범위 종료, span 종료가 모두 예외를 던지는 Tracer
    private static Mocks brokenSpanTracer() {
        Tracer broken = mock(Tracer.class);
        Span.Builder builder = mock(Span.Builder.class);
        Span span = mock(Span.class);
        Tracer.SpanInScope scope = mock(Tracer.SpanInScope.class);
        given(broken.spanBuilder()).willReturn(builder);
        given(builder.name(any())).willReturn(builder);
        given(builder.addLink(any())).willReturn(builder);
        given(builder.start()).willReturn(span);
        TraceContext.Builder contextBuilder = mock(TraceContext.Builder.class, RETURNS_SELF);
        given(contextBuilder.build()).willReturn(mock(TraceContext.class));
        given(broken.traceContextBuilder()).willReturn(contextBuilder);
        given(broken.withSpan(span)).willReturn(scope);
        given(span.tag(anyString(), anyString())).willThrow(new IllegalStateException("가상 속성 오류"));
        given(span.error(any())).willThrow(new IllegalStateException("가상 오류 기록 실패"));
        doThrow(new IllegalStateException("가상 범위 종료 오류")).when(scope).close();
        doThrow(new IllegalStateException("가상 종료 오류")).when(span).end();
        return new Mocks(broken, span, scope);
    }

    private static void assertSyntheticError(SpanData task, String description) {
        assertThat(task.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
        assertThat(task.getStatus().getDescription()).isEqualTo(description);
        assertThat(task.getEvents()).singleElement().satisfies(event -> {
            assertThat(event.getAttributes().get(EXCEPTION_TYPE)).isEqualTo(IncidentTaskTracing.Signal.class.getCanonicalName());
            assertThat(event.getAttributes().get(EXCEPTION_MESSAGE)).isEqualTo(description);
        });
    }

    // 모든 span의 속성·이벤트·상태 설명·Link 속성에 UUID·가상환자 표식·원본 예외 문구가 없어야 한다
    private void assertNoSensitiveData() {
        List<String> values = new ArrayList<>();
        for (SpanData span : spanExporter.getFinishedSpanItems()) {
            collect(values, span.getAttributes());
            values.add(span.getStatus().getDescription());
            for (EventData event : span.getEvents()) {
                collect(values, event.getAttributes());
            }
            for (LinkData link : span.getLinks()) {
                collect(values, link.getAttributes());
            }
        }
        assertThat(values).noneMatch(value -> value != null
                && (UUID_PATTERN.matcher(value).find() || value.contains(MARKER) || value.contains("Failing row")
                || value.contains("referralId") || value.contains("가상 DB")));
    }

    private static void collect(List<String> values, Attributes attributes) {
        for (Map.Entry<AttributeKey<?>, Object> entry : attributes.asMap().entrySet()) {
            values.add(String.valueOf(entry.getValue()));
        }
    }
}
