package healoworld.referral_service.application.service;

import healoworld.referral_service.global.tracing.TraceParent;
import io.micrometer.tracing.Link;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;

/**
 * 장애 후속 처리 작업 1건(선점 성공 이후)을 "incident task process" span으로 감싸고, 최초 장애 span을 Span Link로 잇는다.
 * <p>
 * - 부모: 현재 span(스케줄러 실행 span). 장애 trace를 부모로 쓰지 않으므로 처리 기록은 스케줄러 회차 trace에 남는다
 * - Link: 장애 저장 때 남긴 traceparent가 유효할 때만 1개 (span 시작 전에 추가한다). 없거나 무효면 Link 없이 만든다
 * - 속성: incident.task.outcome / result_code / failure_kind만, 업무에 정의된 고정 값만 쓴다.
 *   ID·환자 정보·원본 예외 메시지·last_error는 넣지 않는다
 * - 상태: FAILED와 예상하지 못한 예외만 ERROR. 원본 예외 대신 고정 문구의 {@link Signal}을 기록한다
 *   (Micrometer {@code Span.error(Throwable)}은 예외 메시지를 상태 설명으로 복사하기 때문)
 * - 계측 실패(Tracer 없음, span 생성·범위 설정·속성·종료 실패)는 업무 결과를 바꾸지 않는다. 모든 메서드는 예외를 던지지 않는다
 */
@Slf4j
final class IncidentTaskTracing {

    static final String SPAN_NAME = "incident task process";
    static final String OUTCOME_TAG = "incident.task.outcome";
    static final String RESULT_CODE_TAG = "incident.task.result_code";
    static final String FAILURE_KIND_TAG = "incident.task.failure_kind";

    static final String FAILED_DESCRIPTION = "incident task failed";
    static final String UNEXPECTED_DESCRIPTION = "incident task unexpected error";

    private final ObjectProvider<Tracer> tracerProvider;

    IncidentTaskTracing(ObjectProvider<Tracer> tracerProvider) {
        this.tracerProvider = tracerProvider;
    }

    /** 선점 성공 직후에 호출한다. span을 현재 범위로 연 핸들을 돌려준다. 만들 수 없으면 아무것도 하지 않는 핸들 */
    TaskSpan start(String incidentTraceParent) {
        try {
            Tracer tracer = tracerProvider.getIfAvailable();
            if (tracer == null) {
                return TaskSpan.NOOP;
            }
            Span span = newSpan(tracer, incidentTraceParent);
            try {
                return new TaskSpan(span, tracer.withSpan(span));
            } catch (RuntimeException e) {
                endQuietly(span);
                throw e;
            }
        } catch (RuntimeException e) {
            log.warn("장애 후속 처리 span을 만들지 못해 span 없이 처리한다 cause={}", e.getClass().getSimpleName());
            return TaskSpan.NOOP;
        }
    }

    private static Span newSpan(Tracer tracer, String incidentTraceParent) {
        Span.Builder builder = tracer.spanBuilder().name(SPAN_NAME);
        Span current = tracer.currentSpan();
        if (current != null) {
            builder = builder.setParent(current.context());
        }
        TraceContext linked = linkedContext(tracer, incidentTraceParent);
        if (linked != null) {
            builder = builder.addLink(new Link(linked));
        }
        return builder.start();
    }

    // 저장된 traceparent → Link 대상. 없거나 무효(기존 데이터·잘못 저장된 값)면 null
    private static TraceContext linkedContext(Tracer tracer, String traceParent) {
        return TraceParent.parse(traceParent)
                .map(parsed -> tracer.traceContextBuilder()
                        .traceId(parsed.traceId())
                        .spanId(parsed.spanId())
                        .sampled(parsed.sampled())
                        .build())
                .orElse(null);
    }

    private static void endQuietly(Span span) {
        try {
            span.end();
        } catch (RuntimeException e) {
            log.debug("장애 후속 처리 span 종료 실패 cause={}", e.getClass().getSimpleName());
        }
    }

    /**
     * 작업 1건의 span. 결과는 업무 트랜잭션이 끝난(커밋 또는 롤백 확정) 뒤에만 기록한다.
     * 결과는 처음 한 번만 기록하고, end()는 정상·예외 모두에서 한 번 호출한다
     */
    static class TaskSpan {

        static final TaskSpan NOOP = new TaskSpan(null, null);

        private final Span span;
        private final Tracer.SpanInScope scope;
        private boolean recorded;
        private boolean ended;

        private TaskSpan(Span span, Tracer.SpanInScope scope) {
            this.span = span;
            this.scope = scope;
        }

        // T2 커밋 후: SUCCEEDED + 실제 처리 결과 코드 (SKIPPED_* 포함). 상태는 ERROR로 두지 않는다
        void succeeded(String resultCode) {
            record(() -> {
                span.tag(OUTCOME_TAG, IncidentProcessingService.Outcome.SUCCEEDED.name());
                span.tag(RESULT_CODE_TAG, resultCode);
            });
        }

        // T3 커밋 후(markFailed 1건): FAILED + 실패 분류. 상태 ERROR
        void failed(String failureKind) {
            record(() -> {
                span.tag(OUTCOME_TAG, IncidentProcessingService.Outcome.FAILED.name());
                span.tag(FAILURE_KIND_TAG, failureKind);
                span.error(new Signal(FAILED_DESCRIPTION));
            });
        }

        // T2 롤백(markSucceeded 0건) 또는 T3 0건: 다른 작업자가 잠금을 가져가 내 결과를 기록하지 않았다. 상태 ERROR 아님
        void leaseLost() {
            record(() -> span.tag(OUTCOME_TAG, IncidentProcessingService.Outcome.LEASE_LOST.name()));
        }

        // 결과를 기록하기 전에 예외가 빠져나갔다 (T3 실패 기록 자체의 오류 등). 결과 속성 없이 상태만 ERROR
        void unexpected() {
            record(() -> span.error(new Signal(UNEXPECTED_DESCRIPTION)));
        }

        // 범위를 닫아 이전 context(스케줄러 span)와 MDC로 돌아간 뒤 span을 끝낸다
        void end() {
            if (span == null || ended) {
                return;
            }
            ended = true;
            try {
                scope.close();
            } catch (RuntimeException e) {
                log.debug("장애 후속 처리 span 범위 종료 실패 cause={}", e.getClass().getSimpleName());
            }
            endQuietly(span);
        }

        private void record(Runnable action) {
            if (span == null || recorded || ended) {
                return;
            }
            recorded = true;
            try {
                action.run();
            } catch (RuntimeException e) {
                log.debug("장애 후속 처리 span 결과 기록 실패 cause={}", e.getClass().getSimpleName());
            }
        }
    }

    /**
     * span 상태를 ERROR로 표시하기 위한 합성 계측용 예외. 업무 예외가 아니며 던지지 않는다.
     * 원본 cause·메시지를 연결하지 않고(고정 문구만), 스택 트레이스도 만들지 않는다
     */
    static final class Signal extends RuntimeException {
        Signal(String description) {
            super(description, null, false, false);
        }
    }
}
