package healoworld.referral_service.application.service;

import healoworld.referral_service.application.service.IncidentProcessingService.Outcome;
import healoworld.referral_service.domain.entity.EquipmentIncident;
import healoworld.referral_service.domain.entity.Examination;
import healoworld.referral_service.domain.entity.IncidentReferral;
import healoworld.referral_service.domain.entity.Referral;
import healoworld.referral_service.domain.entity.ReferralHistory;
import healoworld.referral_service.domain.entity.Reservation;
import healoworld.referral_service.domain.enums.ExaminationStatus;
import healoworld.referral_service.domain.enums.Reason;
import healoworld.referral_service.domain.enums.ReferralStatus;
import healoworld.referral_service.domain.enums.ReservationStatus;
import healoworld.referral_service.global.exception.BaseException;
import healoworld.referral_service.global.exception.ErrorCode;
import healoworld.referral_service.infrastructure.repository.ExaminationRepository;
import healoworld.referral_service.infrastructure.repository.IncidentAffectedReferralRepository;
import healoworld.referral_service.infrastructure.repository.ReferralHistoryRepository;
import healoworld.referral_service.infrastructure.repository.ReferralRepository;
import healoworld.referral_service.infrastructure.repository.IncidentReferralRepository;
import healoworld.referral_service.infrastructure.repository.IncidentReservationRepository;
import healoworld.referral_service.support.DomainFixtures;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import io.micrometer.tracing.Tracer;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;

import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.never;

// 상태 판단 분기, 성공·실패 기록, 잠금 상실 처리를 Mock으로 검증한다 (트랜잭션 매니저도 Mock이라 실제 트랜잭션은 없다)
@ExtendWith({MockitoExtension.class, OutputCaptureExtension.class})
class IncidentProcessingServiceTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 11, 2, 14, 0, 0, 123_456_789);
    private static final LocalDateTime CLAIMED_AT = NOW.truncatedTo(ChronoUnit.MICROS);
    private static final LocalDateTime LOCKED_UNTIL = CLAIMED_AT.plusMinutes(5);
    // 한국 시간 NOW에 고정한 시계 (시각을 지정하지 않은 process(id)가 쓰는 현재 시각)
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private static final Clock CLOCK = Clock.fixed(NOW.atZone(SEOUL).toInstant(), SEOUL);
    // 이력의 event_id로 쓰는 장애 원본 이벤트 ID를 가진 장애 (가상 데이터)
    private static final UUID SOURCE_EVENT_ID = UUID.randomUUID();
    private static final EquipmentIncident INCIDENT = EquipmentIncident.occur(SOURCE_EVENT_ID, UUID.randomUUID(),
            UUID.randomUUID(), "가상 장애 사유", NOW, NOW, NOW.plusHours(2));

    @Mock
    private IncidentReferralRepository incidentReferralRepository;

    @Mock
    private IncidentAffectedReferralRepository incidentAffectedReferralRepository;

    @Mock
    private IncidentReservationRepository incidentReservationRepository;

    @Mock
    private PlatformTransactionManager transactionManager;

    // 기본값 Optional.empty(): 검사가 없는 의뢰는 기존처럼 차단한다
    @Mock
    private ExaminationRepository examinationRepository;

    @Mock
    private ReferralHistoryRepository referralHistoryRepository;

    @Mock
    private ReferralRepository referralRepository;

    @Mock
    private NotificationService notificationService;

    private IncidentProcessingService service;

    private final UUID taskId = UUID.randomUUID();
    private Referral referral;
    private Reservation reservation;

    @BeforeEach
    void setUp() {
        service = new IncidentProcessingService(
                incidentReferralRepository,
                incidentAffectedReferralRepository,
                incidentReservationRepository,
                notificationService,
                examinationRepository,
                // 실제 이력 서비스를 써서 referralHistoryRepository.save()까지 검증한다 (referralRepository는 이력 기록에 쓰이지 않음)
                new ReferralHistoryService(referralHistoryRepository, referralRepository),
                transactionManager,
                Duration.ofMinutes(5),
                Duration.ofMinutes(1),
                CLOCK,
                // 관측 없음(Tracer 빈 없음): 업무 동작만 검증한다. span 검증은 IncidentProcessingTracingTest
                new StaticListableBeanFactory().getBeanProvider(Tracer.class)
        );
    }

    // 의뢰·예약을 원하는 상태로 만들고 의뢰의 현재 예약을 그 예약으로 연결한다
    private void givenState(ReferralStatus referralStatus, ReservationStatus reservationStatus) {
        referral = DomainFixtures.referralIn(referralStatus, UUID.randomUUID());
        reservation = DomainFixtures.reservationIn(reservationStatus, referral);
        ReflectionTestUtils.setField(referral, "currentReservationId", reservation.getId());
    }

    private void givenClaimedTask(UUID referralId, UUID reservationId) {
        given(incidentReferralRepository.claim(taskId, CLAIMED_AT, LOCKED_UNTIL)).willReturn(1);
        given(incidentReferralRepository.findById(taskId))
                .willReturn(Optional.of(IncidentReferral.pending(INCIDENT, referralId, reservationId)));
    }

    private void givenLockedRows() {
        givenClaimedTask(referral.getId(), reservation.getId());
        given(incidentAffectedReferralRepository.findByIdForUpdate(referral.getId())).willReturn(Optional.of(referral));
        given(incidentReservationRepository.findByIdForUpdate(reservation.getId()))
                .willReturn(Optional.of(reservation));
    }

    private void givenMarkSucceeded(int updated) {
        given(incidentReferralRepository.markSucceeded(eq(taskId), eq(LOCKED_UNTIL), anyString(), any()))
                .willReturn(updated);
    }

    private void givenMarkFailed(int updated) {
        given(incidentReferralRepository.markFailed(eq(taskId), eq(LOCKED_UNTIL), anyString(), any(), any()))
                .willReturn(updated);
    }

    private String capturedLastError() {
        ArgumentCaptor<String> lastError = ArgumentCaptor.forClass(String.class);
        then(incidentReferralRepository).should().markFailed(eq(taskId), eq(LOCKED_UNTIL), lastError.capture(), any(),
                any());
        return lastError.getValue();
    }

    private void assertSucceededWith(String resultCode) {
        then(incidentReferralRepository).should().markSucceeded(eq(taskId), eq(LOCKED_UNTIL), eq(resultCode), any());
        then(incidentReferralRepository).should(never()).markFailed(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("선점(claim)이 0이면 아무것도 조회·변경하지 않고 NOT_CLAIMED")
    void notClaimed() {
        given(incidentReferralRepository.claim(taskId, CLAIMED_AT, LOCKED_UNTIL)).willReturn(0);

        assertThat(service.process(taskId, NOW)).isEqualTo(Outcome.NOT_CLAIMED);
        then(incidentAffectedReferralRepository).shouldHaveNoInteractions();
        then(incidentReservationRepository).shouldHaveNoInteractions();
        then(referralHistoryRepository).shouldHaveNoInteractions();
        then(incidentReferralRepository).should(never()).markSucceeded(any(), any(), any(), any());
    }

    @Test
    @DisplayName("선점 시 lockedUntil은 마이크로초로 자른 현재 시각 + 잠금 시간(5분)이다")
    void claimUsesTruncatedLease() {
        given(incidentReferralRepository.claim(any(), any(), any())).willReturn(0);

        service.process(taskId, NOW);

        then(incidentReferralRepository).should().claim(taskId, CLAIMED_AT, LOCKED_UNTIL);
    }

    @Test
    @DisplayName("시각을 지정하지 않은 처리는 한국 시간 현재 시각으로 선점한다")
    void processUsesKoreanClock() {
        given(incidentReferralRepository.claim(any(), any(), any())).willReturn(0);

        service.process(taskId);

        then(incidentReferralRepository).should().claim(taskId, CLAIMED_AT, LOCKED_UNTIL);
    }

    @Test
    @DisplayName("정상 처리 시 예약 차단, 의뢰 재조정 필요 변경 및 알림 생성")
    void normalProcessing() {
        givenState(ReferralStatus.CONFIRMED, ReservationStatus.CONFIRMED);
        givenLockedRows();
        givenMarkSucceeded(1);

        assertThat(service.process(taskId, NOW))
                .isEqualTo(Outcome.SUCCEEDED);

        assertThat(reservation.getReservationStatus())
                .isEqualTo(ReservationStatus.BLOCKED);

        assertThat(referral.getReferralStatus())
                .isEqualTo(ReferralStatus.NEEDS_RESCHEDULE);

        // 재조정 필요 알림 생성 요청 확인
        then(notificationService)
                .should()
                .createRescheduleRequired(
                        any(IncidentReferral.class),
                        eq(referral)
                );

        assertSucceededWith(IncidentProcessingService.RESCHEDULE_REQUIRED);

        // 의뢰 이력: CONFIRMED → NEEDS_RESCHEDULE, 사유 RESERVATION_BLOCKED, 이벤트 ID는 장애 원본 이벤트
        ArgumentCaptor<ReferralHistory> history = ArgumentCaptor.forClass(ReferralHistory.class);
        then(referralHistoryRepository).should().save(history.capture());
        assertThat(history.getValue().getFromStatus()).isEqualTo(ReferralStatus.CONFIRMED);
        assertThat(history.getValue().getToStatus()).isEqualTo(ReferralStatus.NEEDS_RESCHEDULE);
        assertThat(history.getValue().getReason()).isEqualTo(Reason.RESERVATION_BLOCKED);
        assertThat(history.getValue().getEventId()).isEqualTo(SOURCE_EVENT_ID);
        assertThat(history.getValue().getReferral()).isSameAs(referral);
        assertThat(history.getValue().getReservation()).isSameAs(reservation);
        assertThat(history.getValue().getChangedBy()).isNull();   // 시스템 자동 처리 (SlotResultService와 같은 방식)
    }

    @Test
    @DisplayName("SCHEDULED 검사가 있으면 기존처럼 예약 차단·의뢰 재조정")
    void scheduledExaminationIsBlocked() {
        givenState(ReferralStatus.CONFIRMED, ReservationStatus.CONFIRMED);
        givenLockedRows();
        givenExamination(ExaminationStatus.SCHEDULED);
        givenMarkSucceeded(1);

        assertThat(service.process(taskId, NOW)).isEqualTo(Outcome.SUCCEEDED);
        assertThat(reservation.getReservationStatus()).isEqualTo(ReservationStatus.BLOCKED);
        assertThat(referral.getReferralStatus()).isEqualTo(ReferralStatus.NEEDS_RESCHEDULE);
        assertSucceededWith(IncidentProcessingService.RESCHEDULE_REQUIRED);
    }

    @Test
    @DisplayName("IN_PROGRESS 검사면 예약·의뢰를 바꾸지 않고 SKIPPED_IN_PROGRESS, 이력·알림 없음")
    void inProgressExaminationIsSkipped() {
        givenState(ReferralStatus.CONFIRMED, ReservationStatus.CONFIRMED);
        givenLockedRows();
        givenExamination(ExaminationStatus.IN_PROGRESS);
        givenMarkSucceeded(1);

        assertThat(service.process(taskId, NOW)).isEqualTo(Outcome.SUCCEEDED);
        assertThat(reservation.getReservationStatus()).isEqualTo(ReservationStatus.CONFIRMED);
        assertThat(referral.getReferralStatus()).isEqualTo(ReferralStatus.CONFIRMED);
        assertSucceededWith(IncidentProcessingService.SKIPPED_IN_PROGRESS);
        then(notificationService).shouldHaveNoInteractions();
        then(referralHistoryRepository).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("COMPLETED 검사면 예약·의뢰를 바꾸지 않고 SKIPPED_COMPLETED, 이력·알림 없음")
    void completedExaminationIsSkipped() {
        givenState(ReferralStatus.CONFIRMED, ReservationStatus.CONFIRMED);
        givenLockedRows();
        givenExamination(ExaminationStatus.COMPLETED);
        givenMarkSucceeded(1);

        assertThat(service.process(taskId, NOW)).isEqualTo(Outcome.SUCCEEDED);
        assertThat(reservation.getReservationStatus()).isEqualTo(ReservationStatus.CONFIRMED);
        assertThat(referral.getReferralStatus()).isEqualTo(ReferralStatus.CONFIRMED);
        assertSucceededWith(IncidentProcessingService.SKIPPED_COMPLETED);
        then(notificationService).shouldHaveNoInteractions();
        then(referralHistoryRepository).shouldHaveNoInteractions();
    }

    private void givenExamination(ExaminationStatus status) {
        Examination examination = Examination.schedule(referral.getId(), reservation.getId(), UUID.randomUUID());
        ReflectionTestUtils.setField(examination, "status", status);
        given(examinationRepository.findByReferralIdForUpdate(referral.getId())).willReturn(Optional.of(examination));
    }

    @Test
    @DisplayName("이미 NEEDS_RESCHEDULE + BLOCKED면 상태·이력은 다시 바꾸지 않고 ALREADY_BLOCKED, 누락된 재조정 알림은 보완 요청한다")
    void alreadyBlocked() {
        givenState(ReferralStatus.NEEDS_RESCHEDULE, ReservationStatus.BLOCKED);
        LocalDateTime endedAt = reservation.getEndedAt();
        givenLockedRows();
        givenMarkSucceeded(1);

        assertThat(service.process(taskId, NOW)).isEqualTo(Outcome.SUCCEEDED);
        assertThat(reservation.getEndedAt()).isEqualTo(endedAt);
        assertSucceededWith(IncidentProcessingService.ALREADY_BLOCKED);

        // 다른 경로(SlotsBlocked 등)가 알림 없이 먼저 차단했을 수 있으므로 알림 생성을 요청한다
        // (이미 같은 예약의 알림이 있으면 NotificationService가 만들지 않는다)
        then(notificationService).should().createRescheduleRequired(any(IncidentReferral.class), eq(referral));
        then(referralHistoryRepository).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("의뢰가 CANCELED면 아무것도 바꾸지 않고 SKIPPED_CANCELED")
    void canceledReferral() {
        givenState(ReferralStatus.CANCELED, ReservationStatus.CANCELED);
        givenLockedRows();
        givenMarkSucceeded(1);

        assertThat(service.process(taskId, NOW)).isEqualTo(Outcome.SUCCEEDED);
        assertThat(referral.getReferralStatus()).isEqualTo(ReferralStatus.CANCELED);
        assertSucceededWith(IncidentProcessingService.SKIPPED_CANCELED);

        // 취소된 의뢰에는 알림을 생성하지 않음
        then(notificationService).shouldHaveNoInteractions();
        then(referralHistoryRepository).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("현재 예약이 CANCELED면(의뢰는 CONFIRMED) 아무것도 바꾸지 않고 SKIPPED_CANCELED")
    void canceledReservation() {
        givenState(ReferralStatus.CONFIRMED, ReservationStatus.CANCELED);
        givenLockedRows();
        givenMarkSucceeded(1);

        assertThat(service.process(taskId, NOW)).isEqualTo(Outcome.SUCCEEDED);
        assertThat(referral.getReferralStatus()).isEqualTo(ReferralStatus.CONFIRMED);
        assertThat(reservation.getReservationStatus()).isEqualTo(ReservationStatus.CANCELED);
        assertSucceededWith(IncidentProcessingService.SKIPPED_CANCELED);
        then(notificationService).shouldHaveNoInteractions();
        then(referralHistoryRepository).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("의뢰의 현재 예약이 다른 예약이면(재예약됨) 아무것도 바꾸지 않고 SKIPPED_NOT_CURRENT")
    void notCurrentReservation() {
        givenState(ReferralStatus.CONFIRMED, ReservationStatus.CONFIRMED);
        ReflectionTestUtils.setField(referral, "currentReservationId", UUID.randomUUID());
        givenLockedRows();
        givenMarkSucceeded(1);

        assertThat(service.process(taskId, NOW)).isEqualTo(Outcome.SUCCEEDED);
        assertThat(reservation.getReservationStatus()).isEqualTo(ReservationStatus.CONFIRMED);
        assertThat(referral.getReferralStatus()).isEqualTo(ReferralStatus.CONFIRMED);
        assertSucceededWith(IncidentProcessingService.SKIPPED_NOT_CURRENT);
        then(notificationService).shouldHaveNoInteractions();
        then(referralHistoryRepository).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("markSucceeded가 0이면(잠금 상실) LEASE_LOST이고 실패로 기록하지 않는다")
    void leaseLostOnSuccess() {
        givenState(ReferralStatus.CONFIRMED, ReservationStatus.CONFIRMED);
        givenLockedRows();
        givenMarkSucceeded(0);

        assertThat(service.process(taskId, NOW)).isEqualTo(Outcome.LEASE_LOST);
        then(incidentReferralRepository).should(never()).markFailed(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("처리 중 예외가 나면 같은 잠금 값으로 FAILED를 기록하고, 다음 재시도 시각은 1분 뒤다")
    void exceptionIsRecordedAsFailed() {
        givenState(ReferralStatus.CONFIRMED, ReservationStatus.CONFIRMED);
        givenLockedRows();
        given(incidentReferralRepository.markSucceeded(any(), any(), any(), any()))
                .willThrow(new IllegalStateException("가상 DB 오류"));
        givenMarkFailed(1);

        assertThat(service.process(taskId, NOW)).isEqualTo(Outcome.FAILED);
        // 예외 종류는 남기지만 예외 원본 메시지는 남기지 않는다
        assertThat(capturedLastError()).isEqualTo(IncidentProcessingService.RETRYABLE + " IllegalStateException");

        ArgumentCaptor<LocalDateTime> nextRetryAt = ArgumentCaptor.forClass(LocalDateTime.class);
        ArgumentCaptor<LocalDateTime> failedAt = ArgumentCaptor.forClass(LocalDateTime.class);
        then(incidentReferralRepository).should().markFailed(eq(taskId), eq(LOCKED_UNTIL), anyString(),
                nextRetryAt.capture(), failedAt.capture());
        assertThat(nextRetryAt.getValue()).isEqualTo(failedAt.getValue().plusMinutes(1));
    }

    @Test
    @DisplayName("실패 기록(markFailed)이 0이면 잠금이 이미 넘어간 것이므로 LEASE_LOST")
    void leaseLostOnFailure() {
        givenState(ReferralStatus.CONFIRMED, ReservationStatus.CONFIRMED);
        givenLockedRows();
        given(incidentReferralRepository.markSucceeded(any(), any(), any(), any()))
                .willThrow(new IllegalStateException("가상 DB 오류"));
        givenMarkFailed(0);

        assertThat(service.process(taskId, NOW)).isEqualTo(Outcome.LEASE_LOST);
    }

    @Test
    @DisplayName("예약이 작업의 의뢰에 속하지 않으면 상태를 바꾸지 않고 DATA_INCONSISTENCY로 FAILED")
    void reservationOfOtherReferral() {
        givenState(ReferralStatus.CONFIRMED, ReservationStatus.CONFIRMED);
        Referral otherReferral = DomainFixtures.referralIn(ReferralStatus.CONFIRMED, UUID.randomUUID());
        ReflectionTestUtils.setField(otherReferral, "currentReservationId", reservation.getId());
        givenClaimedTask(otherReferral.getId(), reservation.getId());
        given(incidentAffectedReferralRepository.findByIdForUpdate(otherReferral.getId()))
                .willReturn(Optional.of(otherReferral));
        given(incidentReservationRepository.findByIdForUpdate(reservation.getId()))
                .willReturn(Optional.of(reservation));
        givenMarkFailed(1);

        assertThat(service.process(taskId, NOW)).isEqualTo(Outcome.FAILED);
        assertThat(capturedLastError()).startsWith(IncidentProcessingService.DATA_INCONSISTENCY);
        assertThat(reservation.getReservationStatus()).isEqualTo(ReservationStatus.CONFIRMED);
        assertThat(otherReferral.getReferralStatus()).isEqualTo(ReferralStatus.CONFIRMED);
        then(incidentReferralRepository).should(never()).markSucceeded(any(), any(), any(), any());
    }

    @Test
    @DisplayName("의뢰가 없으면 예약을 조회하지 않고 DATA_INCONSISTENCY로 FAILED")
    void missingReferral() {
        UUID referralId = UUID.randomUUID();
        givenClaimedTask(referralId, UUID.randomUUID());
        given(incidentAffectedReferralRepository.findByIdForUpdate(referralId)).willReturn(Optional.empty());
        givenMarkFailed(1);

        assertThat(service.process(taskId, NOW)).isEqualTo(Outcome.FAILED);
        assertThat(capturedLastError()).startsWith(IncidentProcessingService.DATA_INCONSISTENCY);
        then(incidentReservationRepository).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("예약이 없으면 DATA_INCONSISTENCY로 FAILED")
    void missingReservation() {
        givenState(ReferralStatus.CONFIRMED, ReservationStatus.CONFIRMED);
        givenClaimedTask(referral.getId(), reservation.getId());
        given(incidentAffectedReferralRepository.findByIdForUpdate(referral.getId())).willReturn(Optional.of(referral));
        given(incidentReservationRepository.findByIdForUpdate(reservation.getId())).willReturn(Optional.empty());
        givenMarkFailed(1);

        assertThat(service.process(taskId, NOW)).isEqualTo(Outcome.FAILED);
        assertThat(capturedLastError()).startsWith(IncidentProcessingService.DATA_INCONSISTENCY);
        assertThat(referral.getReferralStatus()).isEqualTo(ReferralStatus.CONFIRMED);
    }

    @Test
    @DisplayName("의뢰 PENDING + 예약 CONFIRMED(Saga 진행 중)는 상태를 바꾸지 않고 RETRYABLE로 FAILED")
    void sagaInProgressIsRetryable() {
        givenState(ReferralStatus.PENDING, ReservationStatus.CONFIRMED);
        givenLockedRows();
        givenMarkFailed(1);

        assertThat(service.process(taskId, NOW)).isEqualTo(Outcome.FAILED);
        assertThat(capturedLastError()).startsWith(IncidentProcessingService.RETRYABLE);
        assertThat(reservation.getReservationStatus()).isEqualTo(ReservationStatus.CONFIRMED);
        assertThat(referral.getReferralStatus()).isEqualTo(ReferralStatus.PENDING);
    }

    @Test
    @DisplayName("정책이 없는 조합(NEEDS_RESCHEDULE + CONFIRMED)은 상태를 바꾸지 않고 UNDECIDED_STATE로 FAILED")
    void undecidedState() {
        givenState(ReferralStatus.NEEDS_RESCHEDULE, ReservationStatus.CONFIRMED);
        givenLockedRows();
        givenMarkFailed(1);

        assertThat(service.process(taskId, NOW)).isEqualTo(Outcome.FAILED);
        assertThat(capturedLastError()).startsWith(IncidentProcessingService.UNDECIDED_STATE);
        assertThat(reservation.getReservationStatus()).isEqualTo(ReservationStatus.CONFIRMED);
    }

    @Test
    @DisplayName("예외 메시지가 아무리 길어도 기록하지 않으므로 last_error는 500자 이내다")
    void longExceptionMessageIsNotStored() {
        givenState(ReferralStatus.CONFIRMED, ReservationStatus.CONFIRMED);
        givenLockedRows();
        given(incidentReferralRepository.markSucceeded(any(), any(), any(), any()))
                .willThrow(new IllegalStateException("가".repeat(1000)));
        givenMarkFailed(1);

        service.process(taskId, NOW);

        assertThat(capturedLastError()).hasSizeLessThanOrEqualTo(500).doesNotContain("가가");
    }

    // ===== 개인정보 보호 =====

    // PostgreSQL NOT NULL 위반 시 실제로 나오는 형태: 실패한 행의 컬럼 값 전체가 메시지에 들어간다
    private static final String PATIENT_NAME = "가상환자홍길동";
    private static final String FAILING_ROW_MESSAGE = "ERROR: null value in column \"referral_status\" of relation "
            + "\"p_referrals\" violates not-null constraint\n  Detail: Failing row contains "
            + "(9b2f..., " + PATIENT_NAME + ", null, ...)";

    @Test
    @DisplayName("DB 제약 위반 메시지에 환자 이름이 있어도 last_error에는 예외 종류와 SQLState만 남는다")
    void constraintViolationMessageIsNotStored() {
        givenState(ReferralStatus.CONFIRMED, ReservationStatus.CONFIRMED);
        givenLockedRows();
        given(incidentReferralRepository.markSucceeded(any(), any(), any(), any()))
                .willThrow(new DataIntegrityViolationException("could not execute statement [" + FAILING_ROW_MESSAGE
                        + "]", new SQLException(FAILING_ROW_MESSAGE, "23502")));
        givenMarkFailed(1);

        assertThat(service.process(taskId, NOW)).isEqualTo(Outcome.FAILED);

        assertThat(capturedLastError())
                .isEqualTo(IncidentProcessingService.RETRYABLE + " DataIntegrityViolationException sqlState=23502")
                .doesNotContain(PATIENT_NAME, "Failing row", "p_referrals");
    }

    @Test
    @DisplayName("도메인 예외(BaseException)는 고정된 ErrorCode 이름만 남긴다")
    void baseExceptionKeepsOnlyErrorCode() {
        givenState(ReferralStatus.CONFIRMED, ReservationStatus.CONFIRMED);
        givenLockedRows();
        given(incidentReferralRepository.markSucceeded(any(), any(), any(), any()))
                .willThrow(new BaseException(ErrorCode.INVALID_RESERVATION_STATUS));
        givenMarkFailed(1);

        service.process(taskId, NOW);

        assertThat(capturedLastError()).isEqualTo(IncidentProcessingService.RETRYABLE
                + " BaseException errorCode=INVALID_RESERVATION_STATUS");
    }

    @Test
    @DisplayName("실패 로그(log.warn)에도 환자 이름·DB 행 값이 남지 않는다")
    void failureLogHasNoPersonalData(CapturedOutput output) {
        givenState(ReferralStatus.CONFIRMED, ReservationStatus.CONFIRMED);
        givenLockedRows();
        given(incidentReferralRepository.markSucceeded(any(), any(), any(), any()))
                .willThrow(new DataIntegrityViolationException("could not execute statement [" + FAILING_ROW_MESSAGE
                        + "]", new SQLException(FAILING_ROW_MESSAGE, "23502")));
        givenMarkFailed(1);

        service.process(taskId, NOW);

        assertThat(output.getOut() + output.getErr())
                .contains("장애 후속 처리 실패", taskId.toString(), "sqlState=23502")
                .doesNotContain(PATIENT_NAME, "Failing row");
    }
}
