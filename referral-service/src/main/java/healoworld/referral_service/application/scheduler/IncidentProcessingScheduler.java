package healoworld.referral_service.application.scheduler;

import healoworld.referral_service.application.service.IncidentProcessingService;
import healoworld.referral_service.domain.enums.IncidentProcessingStatus;
import healoworld.referral_service.infrastructure.repository.IncidentReferralRepository;
import healoworld.referral_service.infrastructure.repository.IncidentTaskTraceParent;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Slf4j
@Component
@ConditionalOnProperty(
        prefix = "itda.incident-processing.scheduler",
        name = "enabled",
        havingValue = "true"
)
public class IncidentProcessingScheduler {

    private final IncidentReferralRepository incidentReferralRepository;
    private final IncidentProcessingService incidentProcessingService;
    private final int batchSize;
    // 처리 가능 작업(next_retry_at·locked_until 경과) 판단의 현재 시각 (한국 시간)
    private final Clock clock;

    public IncidentProcessingScheduler(
            IncidentReferralRepository incidentReferralRepository,
            IncidentProcessingService incidentProcessingService,
            @Value("${itda.incident-processing.scheduler.batch-size:50}") int batchSize,
            Clock clock
    ) {
        if (batchSize < 1) {
            throw new IllegalArgumentException("batchSize는 1 이상이어야 합니다.");
        }

        this.incidentReferralRepository = incidentReferralRepository;
        this.incidentProcessingService = incidentProcessingService;
        this.batchSize = batchSize;
        this.clock = clock;
    }

    // 이전 실행이 끝난 후 일정 시간 뒤 다시 실행
    @Scheduled(
            fixedDelayString =
                    "${itda.incident-processing.scheduler.fixed-delay-ms:5000}",
            initialDelayString =
                    "${itda.incident-processing.scheduler.initial-delay-ms:5000}"
    )
    public void processReadyTasks() {

        // 1. 이번 회차에 처리 가능한 작업 조회
        List<UUID> taskIds;

        try {
            taskIds = incidentReferralRepository.findReadyTaskIds(
                    LocalDateTime.now(clock),
                    IncidentProcessingStatus.PENDING,
                    IncidentProcessingStatus.FAILED,
                    IncidentProcessingStatus.PROCESSING,
                    PageRequest.of(0, batchSize)
            );
        } catch (RuntimeException e) {
            log.error("장애 후속 처리 작업 조회 실패", e);
            return;
        }

        if (taskIds.isEmpty()) {
            return;
        }

        log.info("장애 후속 처리 시작. 대상 작업 수={}", taskIds.size());

        // 관측 전용: 작업 span이 Link로 가리킬 최초 장애 trace를 배치 단위로 한 번 조회한다
        Map<UUID, String> incidentTraceParents = findIncidentTraceParents(taskIds);

        // 2. 작업별로 독립적으로 처리
        for (UUID taskId : taskIds) {
            try {
                IncidentProcessingService.Outcome outcome =
                        incidentProcessingService.processWithTraceLink(taskId, incidentTraceParents.get(taskId));

                log.debug(
                        "장애 후속 처리 결과. taskId={}, outcome={}",
                        taskId,
                        outcome
                );

            } catch (RuntimeException e) {
                // 한 작업에서 예외가 나더라도 다른 작업은 계속 처리
                log.error(
                        "장애 후속 처리 중 예상하지 못한 오류. taskId={}",
                        taskId,
                        e
                );
            }
        }

        log.info("장애 후속 처리 회차 종료. 조회 작업 수={}", taskIds.size());
    }

    // 작업 ID → 장애 trace_parent. 비어 있지 않은 배치에서만 1번 조회한다 (작업별 조회 없음)
    // 관측 정보라 조회에 실패하면 빈 결과로 두고 Link 없이 처리를 계속한다. 읽기 전용 트랜잭션이라 업무 트랜잭션과 분리된다
    private Map<UUID, String> findIncidentTraceParents(List<UUID> taskIds) {
        try {
            Map<UUID, String> traceParents = new HashMap<>();
            for (IncidentTaskTraceParent row : incidentReferralRepository.findIncidentTraceParents(taskIds)) {
                traceParents.put(row.getTaskId(), row.getTraceParent());
            }
            return traceParents;
        } catch (RuntimeException e) {
            log.warn("장애 trace context 조회 실패, Link 없이 처리한다 cause={}", e.getClass().getSimpleName());
            return Map.of();
        }
    }
}
