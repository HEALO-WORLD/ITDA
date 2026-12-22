package healoworld.referral_service.infrastructure.repository;

import java.util.UUID;

// 후속 처리 작업 ID와 그 작업이 속한 장애의 trace_parent (관측 전용 조회 결과)
public interface IncidentTaskTraceParent {

    UUID getTaskId();

    String getTraceParent();
}
