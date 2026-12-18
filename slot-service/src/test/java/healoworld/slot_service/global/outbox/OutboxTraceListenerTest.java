package healoworld.slot_service.global.outbox;

import healoworld.slot_service.support.FixedClockConfig;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.otel.bridge.OtelCurrentTraceContext;
import io.micrometer.tracing.otel.bridge.OtelPropagator;
import io.micrometer.tracing.otel.bridge.OtelTracer;
import io.micrometer.tracing.propagation.Propagator;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class OutboxTraceListenerTest {

    // 운영과 같은 OpenTelemetry 구현체 + W3C 전파 방식으로 Micrometer Tracer를 만든다
    private SdkTracerProvider tracerProvider;
    private Tracer tracer;
    private OutboxTraceListener listener;

    @BeforeEach
    void setUp() {
        tracerProvider = SdkTracerProvider.builder().build();
        listener = listenerWith(tracerProvider);
    }

    @AfterEach
    void tearDown() {
        tracerProvider.close();
    }

    @Test
    void 진행_중인_trace가_있으면_W3C_traceparent를_기록한다() {
        OutboxEvent event = outboxEvent();
        Span span = tracer.nextSpan().name("요청").start();

        try (Tracer.SpanInScope ignored = tracer.withSpan(span)) {
            listener.captureTraceParent(event);
        } finally {
            span.end();
        }

        // OpenTelemetry SDK는 W3C Trace Context Level 2의 random 플래그(0x02)도 켜므로 flags는 01이 아니라 03일 수 있다
        // 플래그 값 전체가 아니라 sampled 비트(0x01)만 확인한다
        assertThat(event.getTraceParent())
                .startsWith("00-" + span.context().traceId() + "-" + span.context().spanId() + "-");
        assertThat(sampledBit(event.getTraceParent())).isTrue();
    }

    @Test
    void 샘플링되지_않은_trace는_sampled_비트를_끈_채_기록해_발행할_때도_샘플링하지_않는다() {
        tracerProvider.close();
        tracerProvider = SdkTracerProvider.builder().setSampler(Sampler.alwaysOff()).build();
        listener = listenerWith(tracerProvider);
        OutboxEvent event = outboxEvent();
        Span span = tracer.nextSpan().name("요청").start();

        try (Tracer.SpanInScope ignored = tracer.withSpan(span)) {
            listener.captureTraceParent(event);
        } finally {
            span.end();
        }

        assertThat(event.getTraceParent()).isNotNull();
        assertThat(sampledBit(event.getTraceParent())).isFalse();
    }

    @Test
    void 진행_중인_trace가_없으면_기록하지_않는다() {
        OutboxEvent event = outboxEvent();

        listener.captureTraceParent(event);

        assertThat(event.getTraceParent()).isNull();
    }

    @Test
    void Tracer_빈이_없으면_기록하지_않는다() {
        StaticListableBeanFactory empty = new StaticListableBeanFactory();
        OutboxTraceListener noTracing = new OutboxTraceListener(empty.getBeanProvider(Tracer.class),
                empty.getBeanProvider(Propagator.class));
        OutboxEvent event = outboxEvent();

        noTracing.captureTraceParent(event);

        assertThat(event.getTraceParent()).isNull();
    }

    private OutboxTraceListener listenerWith(SdkTracerProvider provider) {
        io.opentelemetry.api.trace.Tracer otelTracer = provider.get("test");
        tracer = new OtelTracer(otelTracer, new OtelCurrentTraceContext(), event -> { });
        Propagator propagator = new OtelPropagator(
                ContextPropagators.create(W3CTraceContextPropagator.getInstance()), otelTracer);

        StaticListableBeanFactory beanFactory = new StaticListableBeanFactory();
        beanFactory.addBean("tracer", tracer);
        beanFactory.addBean("propagator", propagator);
        return new OutboxTraceListener(beanFactory.getBeanProvider(Tracer.class),
                beanFactory.getBeanProvider(Propagator.class));
    }

    // traceparent = version-traceId-spanId-flags, flags의 최하위 비트가 sampled
    private static boolean sampledBit(String traceParent) {
        String flags = traceParent.substring(traceParent.lastIndexOf('-') + 1);
        return (Integer.parseInt(flags, 16) & 0x01) == 0x01;
    }

    private OutboxEvent outboxEvent() {
        UUID slotId = UUID.randomUUID();
        return OutboxEvent.create(UUID.randomUUID(), "SLOT", slotId, "slot-results",
                slotId.toString(), "SlotHeld", "{}", FixedClockConfig.NOW);
    }
}
