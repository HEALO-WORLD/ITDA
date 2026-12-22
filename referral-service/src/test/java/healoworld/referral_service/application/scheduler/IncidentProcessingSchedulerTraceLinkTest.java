package healoworld.referral_service.application.scheduler;

import healoworld.referral_service.application.service.IncidentProcessingService;
import healoworld.referral_service.domain.enums.IncidentProcessingStatus;
import healoworld.referral_service.infrastructure.repository.IncidentReferralRepository;
import healoworld.referral_service.infrastructure.repository.IncidentTaskTraceParent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageRequest;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * 스케줄러가 작업 span의 Link 대상(장애 trace_parent)을 배치 단위로 한 번만 조회해 넘기는지 확인한다.
 * 조회는 관측 전용이라 실패해도 업무 처리(작업 조회·처리 순서·처리 횟수)는 같아야 한다
 */
@ExtendWith(MockitoExtension.class)
class IncidentProcessingSchedulerTraceLinkTest {

    private static final int BATCH_SIZE = 50;
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-10T00:30:00Z"), ZoneId.of("Asia/Seoul"));
    private static final String TRACE_A = "00-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-aaaaaaaaaaaaaaaa-01";
    private static final String TRACE_B = "00-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb-bbbbbbbbbbbbbbbb-01";

    @Mock
    private IncidentReferralRepository incidentReferralRepository;

    @Mock
    private IncidentProcessingService incidentProcessingService;

    private IncidentProcessingScheduler scheduler;

    @BeforeEach
    void setUp() {
        scheduler = new IncidentProcessingScheduler(incidentReferralRepository, incidentProcessingService, BATCH_SIZE, CLOCK);
    }

    private void givenReadyTasks(List<UUID> taskIds) {
        when(incidentReferralRepository.findReadyTaskIds(any(LocalDateTime.class), eq(IncidentProcessingStatus.PENDING),
                eq(IncidentProcessingStatus.FAILED), eq(IncidentProcessingStatus.PROCESSING), eq(PageRequest.of(0, BATCH_SIZE))))
                .thenReturn(taskIds);
    }

    @Test
    @DisplayName("빈 배치에서는 trace context를 조회하지 않는다")
    void emptyBatchDoesNotQueryContext() {
        givenReadyTasks(List.of());

        scheduler.processReadyTasks();

        verify(incidentReferralRepository, never()).findIncidentTraceParents(anyCollection());
        verifyNoInteractions(incidentProcessingService);
    }

    @Test
    @DisplayName("작업 조회 실패 시 trace context도 조회하지 않는다")
    void readyQueryFailureSkipsContextQuery() {
        when(incidentReferralRepository.findReadyTaskIds(any(), any(), any(), any(), any()))
                .thenThrow(new IllegalStateException("가상 조회 실패"));

        scheduler.processReadyTasks();

        verify(incidentReferralRepository, never()).findIncidentTraceParents(anyCollection());
    }

    @Test
    @DisplayName("배치마다 1번만 조회하고, 작업마다 자기 장애의 trace_parent를 넘긴다 (서로 다른 장애·NULL 장애 섞임)")
    void passesEachTasksIncidentContext() {
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        UUID legacy = UUID.randomUUID();
        List<UUID> batch = List.of(first, second, legacy);
        givenReadyTasks(batch);
        when(incidentReferralRepository.findIncidentTraceParents(batch))
                .thenReturn(List.of(row(first, TRACE_A), row(second, TRACE_B)));

        scheduler.processReadyTasks();

        verify(incidentReferralRepository, times(1)).findIncidentTraceParents(batch);
        InOrder inOrder = inOrder(incidentProcessingService);
        inOrder.verify(incidentProcessingService).processWithTraceLink(first, TRACE_A);
        inOrder.verify(incidentProcessingService).processWithTraceLink(second, TRACE_B);
        inOrder.verify(incidentProcessingService).processWithTraceLink(legacy, null);
        inOrder.verifyNoMoreInteractions();
    }

    @Test
    @DisplayName("trace context 조회가 실패해도 모든 작업을 순서대로 1번씩 Link 없이 처리한다")
    void contextQueryFailureKeepsProcessing() {
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        givenReadyTasks(List.of(first, second));
        when(incidentReferralRepository.findIncidentTraceParents(anyCollection()))
                .thenThrow(new IllegalStateException("가상 context 조회 실패"));

        scheduler.processReadyTasks();

        InOrder inOrder = inOrder(incidentProcessingService);
        inOrder.verify(incidentProcessingService).processWithTraceLink(first, null);
        inOrder.verify(incidentProcessingService).processWithTraceLink(second, null);
        inOrder.verifyNoMoreInteractions();
    }

    private static IncidentTaskTraceParent row(UUID taskId, String traceParent) {
        return new IncidentTaskTraceParent() {
            @Override
            public UUID getTaskId() {
                return taskId;
            }

            @Override
            public String getTraceParent() {
                return traceParent;
            }
        };
    }
}
