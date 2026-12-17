package healoworld.institution_service.global.config;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.exporter.FinishedSpan;
import io.micrometer.tracing.exporter.SpanExportingPredicate;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 업무 흐름과 무관한 인프라성 span을 Collector로 보내지 않도록 거르는 규칙.
 *
 * <p>왜 이 방식인가(Trace만 제외, 메트릭 유지):
 * <ul>
 *   <li>{@code ObservationPredicate}로 Observation 자체를 끄면 같은 Observation이 만드는 Prometheus 메트릭
 *       ({@code http_server_requests_seconds}, {@code tasks_scheduled_execution_seconds})까지 사라진다.
 *       Grafana 경보(5xx 비율)의 분모가 actuator 요청을 포함하므로 메트릭을 지우면 경보 동작이 바뀐다.</li>
 *   <li>OpenTelemetry {@code Sampler}는 span 시작 시점에 판단하는데, Micrometer는 span 이름과 속성을
 *       Observation 종료 시점에 넣으므로({@code DefaultTracingObservationHandler#onStop}) 시작 시점에는
 *       "/actuator/health" 같은 정보를 알 수 없다.</li>
 *   <li>{@link SpanExportingPredicate}는 span이 끝난 뒤 export 직전에 판단한다. Spring Boot가 모든 빈을
 *       export 경로(CompositeSpanExporter)에 연결하므로 메트릭, 로그의 traceId, 다음 서비스로의 traceparent 전파는
 *       그대로 두고 Tempo 저장만 막는다.</li>
 * </ul>
 *
 * <p>안전 조건:
 * <ul>
 *   <li><b>부모가 없는 루트 span만</b> 제외한다. 업무 요청 trace 안에 들어간 span은 이름이나 속성이 같아도
 *       제외하지 않으므로 업무 trace가 중간에 끊기지 않는다. 아래 대상은 모두 자식 span이 없는 단독 trace임을 확인했다
 *       (Outbox 발행 span은 OutboxPublisher가 스케줄러 span과 분리해 열기 때문에 스케줄러 span의 자식이 되지 않는다).</li>
 *   <li><b>오류가 기록된 span은 항상 보낸다.</b> 예를 들어 Outbox 폴링 중 DB 조회가 예외로 끝나면
 *       ({@code outcome=ERROR} 또는 exception 이벤트) 장애 분석을 위해 trace를 남긴다.</li>
 * </ul>
 *
 * <p>제외 대상:
 * <ol>
 *   <li>actuator SERVER 요청(Docker 헬스체크, Prometheus 수집): {@code uri}/{@code http.url}이 "/actuator"로 시작</li>
 *   <li>Outbox 폴링 스케줄 실행 span({@code task outboxPublisher.publish}): 이벤트가 없어도 1초마다 생긴다.
 *       실제 발행 span({@code outbox publish}, Kafka send)은 저장해 둔 trace_parent를 부모로 열리므로
 *       원래 업무 trace에 그대로 남는다.</li>
 *   <li>Eureka 레지스트리 통신 CLIENT span(등록·heartbeat·목록 조회)</li>
 *   <li>Redis {@code INFO} 명령 CLIENT span(Redis 헬스체크가 실행하며 업무 코드는 사용하지 않음)</li>
 * </ol>
 * HOLD 만료, 장애 후속 처리, 장비 중단 수명주기, 예약 정합성 점검 등 업무 스케줄러 span은 제외하지 않는다.
 *
 * <p>같은 규칙을 gateway·institution·slot·referral 서비스에 동일하게 둔다(서비스 간 공용 모듈이 없음).
 */
@Component
public class InfrastructureSpanExportingPredicate implements SpanExportingPredicate {

    static final String ACTUATOR_PREFIX = "/actuator";
    static final String OUTBOX_PUBLISHER_CLASS_SUFFIX = ".OutboxPublisher";
    static final String OUTBOX_PUBLISH_METHOD = "publish";

    @Override
    public boolean isExportable(FinishedSpan span) {
        if (!isRoot(span)) {
            return true;
        }
        Map<String, String> tags = span.getTags();
        if (hasError(span, tags)) {
            return true;
        }
        return !(isActuatorRequest(span, tags)
                || isOutboxPollingTask(tags)
                || isEurekaRegistryCall(span, tags)
                || isRedisInfoCommand(span, tags));
    }

    /** OpenTelemetry는 부모가 없으면 0으로 채운 ID("0000000000000000")를 돌려준다. */
    static boolean isRoot(FinishedSpan span) {
        String parentId = span.getParentId();
        return parentId == null || parentId.isEmpty() || parentId.chars().allMatch(c -> c == '0');
    }

    /** tracing 핸들러가 기록한 exception 이벤트, 또는 스케줄 작업 Observation의 outcome=ERROR 태그 */
    static boolean hasError(FinishedSpan span, Map<String, String> tags) {
        return span.getError() != null || "ERROR".equals(tags.get("outcome"));
    }

    private static boolean isActuatorRequest(FinishedSpan span, Map<String, String> tags) {
        return span.getKind() == Span.Kind.SERVER
                && (startsWith(tags.get("uri"), ACTUATOR_PREFIX) || startsWith(tags.get("http.url"), ACTUATOR_PREFIX));
    }

    private static boolean isOutboxPollingTask(Map<String, String> tags) {
        String namespace = tags.get("code.namespace");
        return OUTBOX_PUBLISH_METHOD.equals(tags.get("code.function"))
                && namespace != null && namespace.endsWith(OUTBOX_PUBLISHER_CLASS_SUFFIX);
    }

    private static boolean isEurekaRegistryCall(FinishedSpan span, Map<String, String> tags) {
        if (span.getKind() != Span.Kind.CLIENT) {
            return false;
        }
        String url = tags.get("http.url");
        return "eureka-server".equals(tags.get("client.name")) || (url != null && url.contains("/eureka/"));
    }

    private static boolean isRedisInfoCommand(FinishedSpan span, Map<String, String> tags) {
        return span.getKind() == Span.Kind.CLIENT
                && "redis".equals(tags.get("db.system"))
                && "INFO".equalsIgnoreCase(tags.get("db.operation"));
    }

    private static boolean startsWith(String value, String prefix) {
        return value != null && value.startsWith(prefix);
    }
}
