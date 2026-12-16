package healoworld.institution_service.global.config;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.exporter.FinishedSpan;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 인프라 span export 제외 규칙 단위 테스트.
 * 속성 값은 로컬 Tempo에서 실제로 관찰한 span 속성을 그대로 사용했다.
 */
class InfrastructureSpanExportingPredicateTest {

    private static final String ROOT = "0000000000000000";       // OpenTelemetry의 "부모 없음" 표현
    private static final String CHILD_OF = "00f067aa0ba902b7";
    // Micrometer Span.Kind에는 INTERNAL이 없고, 스케줄러 같은 내부 span은 getKind()가 null이다
    private static final Span.Kind INTERNAL = null;

    private final InfrastructureSpanExportingPredicate predicate = new InfrastructureSpanExportingPredicate();

    @Test
    @DisplayName("actuator health·prometheus 루트 SERVER span은 export하지 않는다")
    void dropsActuatorRoots() {
        assertThat(predicate.isExportable(span(ROOT, Span.Kind.SERVER,
                Map.of("uri", "/actuator/health", "http.url", "/actuator/health")))).isFalse();
        assertThat(predicate.isExportable(span(ROOT, Span.Kind.SERVER,
                Map.of("uri", "/actuator/prometheus", "http.url", "/actuator/prometheus")))).isFalse();
        assertThat(predicate.isExportable(span(null, Span.Kind.SERVER,
                Map.of("uri", "UNKNOWN", "http.url", "/actuator/health")))).as("parentId null도 루트").isFalse();
    }

    @Test
    @DisplayName("Outbox 폴링 스케줄 실행 루트 span은 export하지 않는다")
    void dropsOutboxPollingTask() {
        assertThat(predicate.isExportable(span(ROOT, INTERNAL, Map.of(
                "code.function", "publish",
                "code.namespace", "healoworld.slot_service.global.outbox.OutboxPublisher")))).isFalse();
    }

    @Test
    @DisplayName("Eureka 레지스트리 통신·Redis INFO 루트 CLIENT span은 export하지 않는다")
    void dropsRegistryAndRedisInfo() {
        assertThat(predicate.isExportable(span(ROOT, Span.Kind.CLIENT, Map.of(
                "client.name", "eureka-server", "http.url", "http://eureka-server:8761/eureka/apps/delta")))).isFalse();
        assertThat(predicate.isExportable(span(ROOT, Span.Kind.CLIENT, Map.of(
                "db.system", "redis", "db.operation", "INFO")))).isFalse();
    }

    @Test
    @DisplayName("업무 스케줄러(HOLD 만료·장애 후속 처리·정합성 점검·장비 중단 수명주기) span은 유지한다")
    void keepsBusinessSchedulers() {
        for (String[] task : new String[][]{
                {"expireHolds", "healoworld.slot_service.hold.HoldExpiryScheduler"},
                {"processReadyTasks", "healoworld.referral_service.incident.IncidentProcessingScheduler"},
                {"reconcileReservations", "healoworld.referral_service.reservation.ReservationReconciliationScheduler"},
                {"tick", "healoworld.slot_service.downtime.EquipmentDowntimeLifecycleScheduler"}}) {
            assertThat(predicate.isExportable(span(ROOT, INTERNAL,
                    Map.of("code.function", task[0], "code.namespace", task[1])))).as(task[0]).isTrue();
        }
    }

    @Test
    @DisplayName("업무 API·Kafka·Outbox 실제 발행 span은 유지한다")
    void keepsBusinessSpans() {
        assertThat(predicate.isExportable(span(ROOT, Span.Kind.SERVER,
                Map.of("uri", "/api/v1/slots", "http.url", "/api/v1/slots")))).isTrue();
        assertThat(predicate.isExportable(span(CHILD_OF, Span.Kind.PRODUCER,
                Map.of("messaging.destination.name", "slot-results")))).isTrue();
        assertThat(predicate.isExportable(span(CHILD_OF, INTERNAL, Map.of())))
                .as("outbox publish span(복원한 부모 아래)").isTrue();
        assertThat(predicate.isExportable(span(ROOT, Span.Kind.CLIENT,
                Map.of("db.system", "redis", "db.operation", "SET")))).isTrue();
    }

    @Test
    @DisplayName("업무 trace 안의 자식 span은 조건이 같아도 제외하지 않는다(trace가 끊기지 않게)")
    void keepsChildSpansEvenIfMatching() {
        assertThat(predicate.isExportable(span(CHILD_OF, Span.Kind.SERVER,
                Map.of("uri", "/actuator/health", "http.url", "/actuator/health")))).isTrue();
        assertThat(predicate.isExportable(span(CHILD_OF, INTERNAL, Map.of(
                "code.function", "publish",
                "code.namespace", "healoworld.slot_service.global.outbox.OutboxPublisher")))).isTrue();
    }

    @Test
    @DisplayName("제외 대상이라도 오류가 기록된 루트 span(예: Outbox 폴링 중 DB 예외)은 export한다")
    void keepsErroredRoots() {
        Map<String, String> outboxTaskFailed = Map.of(
                "code.function", "publish",
                "code.namespace", "healoworld.slot_service.global.outbox.OutboxPublisher",
                "outcome", "ERROR", "exception", "CannotCreateTransactionException");
        assertThat(predicate.isExportable(span(ROOT, INTERNAL, outboxTaskFailed))).isTrue();

        FinishedSpan withExceptionEvent = span(ROOT, Span.Kind.SERVER,
                Map.of("uri", "/actuator/health", "http.url", "/actuator/health"));
        when(withExceptionEvent.getError()).thenReturn(new IllegalStateException("health 확인 실패"));
        assertThat(predicate.isExportable(withExceptionEvent)).isTrue();
    }

    private static FinishedSpan span(String parentId, Span.Kind kind, Map<String, String> tags) {
        FinishedSpan span = mock(FinishedSpan.class);
        when(span.getParentId()).thenReturn(parentId);
        when(span.getKind()).thenReturn(kind);
        when(span.getTags()).thenReturn(tags);
        return span;
    }
}
