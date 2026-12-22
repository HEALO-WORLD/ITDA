package healoworld.referral_service.global.deadletter;

import io.micrometer.tracing.Link;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * 관리자 재처리(재발행)를 "dead-letter reprocess" span으로 감싸고, DLT 저장 때 남긴 최초 장애 span을 Span Link로 잇는다.
 * <p>
 * - 부모: 현재 span(관리자 API 요청의 SERVER span). 과거 trace를 부모로 쓰지 않으므로 재처리는 관리자 요청 trace에 남는다
 * - Link: 저장된 traceparent가 유효할 때만 1개. 샘플링되지 않은 context도 유효하면 잇는다 (sampled 비트는 그대로 전달)
 * - 재발행 메시지: span을 현재 범위로 둔 채 보내므로 KafkaTemplate이 재처리 trace의 traceparent를 싣는다.
 *   과거 traceparent를 메시지에 넣지 않는다
 * - 속성: 이 서비스가 DLT로 받는 업무 토픽일 때만 dead_letter.original_topic. ID·payload·관리자 정보는 넣지 않는다
 * - Tracer가 없거나 span을 만들지 못해도 재발행은 그대로 한 번 실행한다. 재발행 결과(예외 포함)는 바꾸지 않는다
 */
@Slf4j
@Component
public class DeadLetterReprocessTracing {

    static final String SPAN_NAME = "dead-letter reprocess";
    static final String ORIGINAL_TOPIC_TAG = "dead_letter.original_topic";

    private final ObjectProvider<Tracer> tracerProvider;

    public DeadLetterReprocessTracing(ObjectProvider<Tracer> tracerProvider) {
        this.tracerProvider = tracerProvider;
    }

    void run(DeadLetterEvent event, Runnable republish) {
        Tracer tracer = tracerProvider.getIfAvailable();
        Span span = tracer == null ? null : startSpan(tracer, event);
        if (span == null) {
            republish.run();
            return;
        }

        Tracer.SpanInScope scope;
        try {
            scope = tracer.withSpan(span);
        } catch (RuntimeException e) {
            span.end();
            republish.run();
            return;
        }

        // 성공·실패 모두 범위를 닫아 이전 context(관리자 요청 span)와 MDC로 돌아가고 span을 끝낸다
        try {
            republish.run();
        } catch (RuntimeException | Error e) {
            span.error(e);
            throw e;
        } finally {
            scope.close();
            span.end();
        }
    }

    // 관측용 span 생성이 실패해도 재처리는 계속한다 (null이면 span 없이 실행)
    private Span startSpan(Tracer tracer, DeadLetterEvent event) {
        try {
            Span.Builder builder = tracer.spanBuilder().name(SPAN_NAME);
            Span current = tracer.currentSpan();
            if (current != null) {
                builder = builder.setParent(current.context());
            }
            TraceContext linked = linkedContext(tracer, event.getTraceParent());
            if (linked != null) {
                builder = builder.addLink(new Link(linked));
            }
            if (DeadLetterConsumer.ORIGINAL_TOPICS.contains(event.getOriginalTopic())) {
                builder = builder.tag(ORIGINAL_TOPIC_TAG, event.getOriginalTopic());
            }
            return builder.start();
        } catch (RuntimeException e) {
            log.warn("실패 메시지 재처리 span을 만들지 못해 span 없이 재발행한다 id={} cause={}",
                    event.getId(), e.getClass().getSimpleName());
            return null;
        }
    }

    // 저장된 traceparent → Link 대상. 없거나 무효(기존 데이터·잘못 저장된 값)면 null
    private static TraceContext linkedContext(Tracer tracer, String traceParent) {
        return DeadLetterTraceParent.parse(traceParent)
                .map(parsed -> tracer.traceContextBuilder()
                        .traceId(parsed.traceId())
                        .spanId(parsed.spanId())
                        .sampled(parsed.sampled())
                        .build())
                .orElse(null);
    }
}
