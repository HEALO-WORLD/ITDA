package healoworld.referral_service.global.tracing;

import healoworld.referral_service.domain.entity.EquipmentIncident;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.otel.bridge.OtelCurrentTraceContext;
import io.micrometer.tracing.otel.bridge.OtelPropagator;
import io.micrometer.tracing.otel.bridge.OtelTracer;
import io.micrometer.tracing.propagation.Propagator;
import io.opentelemetry.api.baggage.propagation.W3CBaggagePropagator;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.context.propagation.TextMapPropagator;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import java.time.LocalDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

/**
 * 장애 저장 시점의 trace context 기록을 운영과 같은 OpenTelemetry 구현(OtelTracer 브리지 + SDK, W3C 전파)으로 확인한다.
 * 실제 INSERT(@PrePersist 호출)·중복·동시 등록은 EquipmentIncidentTraceParentIntegrationTest가 본다
 */
class EquipmentIncidentTraceListenerTest {

    private static final LocalDateTime AT = LocalDateTime.of(2026, 11, 2, 14, 0);

    private SdkTracerProvider tracerProvider;
    private Tracer tracer;
    private Propagator propagator;

    @BeforeEach
    void setUp() {
        tracerProvider = SdkTracerProvider.builder().build();
        build(tracerProvider);
    }

    @AfterEach
    void tearDown() {
        tracerProvider.close();
    }

    private void build(SdkTracerProvider provider) {
        tracer = new OtelTracer(provider.get("test"), new OtelCurrentTraceContext(), event -> { });
        // 운영(Boot)처럼 W3C trace context + baggage를 함께 전파하는 전파기
        propagator = new OtelPropagator(ContextPropagators.create(TextMapPropagator.composite(
                W3CTraceContextPropagator.getInstance(), W3CBaggagePropagator.getInstance())), provider.get("test"));
    }

    @Test
    @DisplayName("진행 중인 span이 있으면 그 span의 traceparent를 기록한다 (sampled 비트 켜짐)")
    void recordsCurrentSpan() {
        EquipmentIncident incident = incident();
        Span span = tracer.nextSpan().name("equipment-events process").start();

        try (Tracer.SpanInScope ignored = tracer.withSpan(span)) {
            listener(tracer, propagator).captureTraceParent(incident);
        } finally {
            span.end();
        }

        assertThat(incident.getTraceParent()).hasSize(TraceParent.LENGTH)
                .startsWith("00-" + span.context().traceId() + "-" + span.context().spanId() + "-");
        assertThat(TraceParent.parse(incident.getTraceParent())).hasValueSatisfying(p -> assertThat(p.sampled()).isTrue());
    }

    @Test
    @DisplayName("baggage·tracestate가 있어도 traceparent만 저장한다")
    void storesOnlyTraceParent() {
        EquipmentIncident incident = incident();
        Propagator noisy = mock(Propagator.class);
        doAnswer(invocation -> {
            Propagator.Setter<Object> setter = invocation.getArgument(2);
            Object carrier = invocation.getArgument(1);
            setter.set(carrier, "traceparent", "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01");
            setter.set(carrier, "tracestate", "vendor=가상값");
            setter.set(carrier, "baggage", "patient=가상환자");
            return null;
        }).when(noisy).inject(any(), any(), any());
        Span span = tracer.nextSpan().name("x").start();

        try (Tracer.SpanInScope ignored = tracer.withSpan(span)) {
            listener(tracer, noisy).captureTraceParent(incident);
        } finally {
            span.end();
        }

        assertThat(incident.getTraceParent()).isEqualTo("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01");
    }

    @Test
    @DisplayName("샘플링되지 않은 trace는 sampled 비트를 끈 채 기록한다")
    void recordsUnsampled() {
        tracerProvider.close();
        tracerProvider = SdkTracerProvider.builder().setSampler(Sampler.alwaysOff()).build();
        build(tracerProvider);
        EquipmentIncident incident = incident();
        Span span = tracer.nextSpan().name("x").start();

        try (Tracer.SpanInScope ignored = tracer.withSpan(span)) {
            listener(tracer, propagator).captureTraceParent(incident);
        } finally {
            span.end();
        }

        assertThat(TraceParent.parse(incident.getTraceParent())).hasValueSatisfying(p -> assertThat(p.sampled()).isFalse());
    }

    @Test
    @DisplayName("진행 중인 span이 없으면 NULL")
    void noCurrentSpan() {
        EquipmentIncident incident = incident();

        listener(tracer, propagator).captureTraceParent(incident);

        assertThat(incident.getTraceParent()).isNull();
    }

    @Test
    @DisplayName("Tracer·Propagator 빈이 없으면 NULL")
    void noTracer() {
        EquipmentIncident incident = incident();
        StaticListableBeanFactory empty = new StaticListableBeanFactory();

        new EquipmentIncidentTraceListener(empty.getBeanProvider(Tracer.class), empty.getBeanProvider(Propagator.class))
                .captureTraceParent(incident);
        listener(tracer, null).captureTraceParent(incident);

        assertThat(incident.getTraceParent()).isNull();
    }

    @Test
    @DisplayName("전파기가 형식이 틀린 값을 주면 NULL, 전파기가 예외를 던져도 예외 없이 NULL")
    void invalidOrFailingPropagator() {
        Propagator invalid = mock(Propagator.class);
        doAnswer(invocation -> {
            Propagator.Setter<Object> setter = invocation.getArgument(2);
            setter.set(invocation.getArgument(1), "traceparent", "00-00000000000000000000000000000000-00f067aa0ba902b7-01");
            return null;
        }).when(invalid).inject(any(), any(), any());
        Propagator failing = mock(Propagator.class);
        doThrow(new IllegalStateException("가상 전파 실패")).when(failing).inject(any(), any(), any());
        EquipmentIncident first = incident();
        EquipmentIncident second = incident();
        Span span = tracer.nextSpan().name("x").start();

        try (Tracer.SpanInScope ignored = tracer.withSpan(span)) {
            listener(tracer, invalid).captureTraceParent(first);
            listener(tracer, failing).captureTraceParent(second);
        } finally {
            span.end();
        }

        assertThat(first.getTraceParent()).isNull();
        assertThat(second.getTraceParent()).isNull();
    }

    @Test
    @DisplayName("한 번 기록한 값은 다시 기록해도 바뀌지 않는다")
    void firstValueWins() {
        EquipmentIncident incident = incident();
        incident.recordTraceParent("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01");

        incident.recordTraceParent("00-11111111111111111111111111111111-2222222222222222-01");

        assertThat(incident.getTraceParent()).isEqualTo("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01");
    }

    private static EquipmentIncidentTraceListener listener(Tracer tracer, Propagator propagator) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        if (tracer != null) {
            beans.addBean("tracer", tracer);
        }
        if (propagator != null) {
            beans.addBean("propagator", propagator);
        }
        ObjectProvider<Tracer> tracers = beans.getBeanProvider(Tracer.class);
        ObjectProvider<Propagator> propagators = beans.getBeanProvider(Propagator.class);
        return new EquipmentIncidentTraceListener(tracers, propagators);
    }

    private static EquipmentIncident incident() {
        return EquipmentIncident.occur(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "가상 장애", AT, AT, AT.plusHours(1));
    }
}
