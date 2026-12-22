package healoworld.referral_service.global.tracing;

import healoworld.referral_service.domain.entity.EquipmentIncident;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import jakarta.persistence.PrePersist;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;

import java.util.HashMap;
import java.util.Map;

/**
 * 장비 장애를 처음 저장(INSERT)하는 시점의 현재 span(W3C traceparent)을 p_equipment_incidents.trace_parent에 남긴다.
 * <p>
 * - 후속 처리는 스케줄러 스레드의 별도 trace에서 일어나므로, 등록 시점에 남겨 둬야 작업 span이 최초 장애 trace를 Link로 가리킬 수 있다
 * - 값: equipment-events 소비 span(장애를 실제로 INSERT한 span). Kafka 레코드 헤더(발행 span)가 아니다
 * - INSERT 때만 실행된다(@PrePersist). 컬럼은 updatable=false라 중복 이벤트·재전달이 값을 덮어쓰지 않는다.
 *   동시 등록에서 UNIQUE 충돌로 진 쪽은 INSERT가 롤백되므로 그 값도 함께 버려진다
 * - traceparent만 저장한다. tracestate·baggage는 저장하지 않는다. {@link TraceParent} 규칙으로 무효면 NULL
 * - Tracer·Propagator·현재 context가 없거나 기록 중 예외가 나도 NULL로 두고 장애 저장은 그대로 진행한다
 * Hibernate가 Spring 빈 컨테이너로 생성하므로 생성자 주입을 받는다 (OutboxTraceListener와 같은 방식).
 */
@Slf4j
public class EquipmentIncidentTraceListener {

    static final String TRACEPARENT = "traceparent";

    private final ObjectProvider<Tracer> tracerProvider;
    private final ObjectProvider<Propagator> propagatorProvider;

    public EquipmentIncidentTraceListener(ObjectProvider<Tracer> tracerProvider,
                                          ObjectProvider<Propagator> propagatorProvider) {
        this.tracerProvider = tracerProvider;
        this.propagatorProvider = propagatorProvider;
    }

    @PrePersist
    void captureTraceParent(EquipmentIncident incident) {
        try {
            String traceParent = currentTraceParent();
            if (traceParent != null) {
                incident.recordTraceParent(traceParent);
            }
        } catch (RuntimeException e) {
            // 관측 정보 기록 실패가 장애 등록을 막지 않게 한다 (예외 메시지는 남기지 않는다)
            log.warn("장애 trace context 기록 생략 cause={}", e.getClass().getSimpleName());
        }
    }

    private String currentTraceParent() {
        Tracer tracer = tracerProvider.getIfAvailable();
        Propagator propagator = propagatorProvider.getIfAvailable();
        if (tracer == null || propagator == null) {
            return null;
        }
        TraceContext context = tracer.currentTraceContext().context();
        if (context == null) {
            return null;
        }
        Map<String, String> carrier = new HashMap<>();
        propagator.inject(context, carrier, Map::put);
        return TraceParent.validOrNull(carrier.get(TRACEPARENT));
    }
}
