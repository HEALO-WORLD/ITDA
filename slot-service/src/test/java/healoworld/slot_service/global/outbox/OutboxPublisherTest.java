package healoworld.slot_service.global.outbox;

import healoworld.slot_service.global.config.ClockConfig;
import healoworld.slot_service.support.FixedClockConfig;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.otel.bridge.OtelCurrentTraceContext;
import io.micrometer.tracing.otel.bridge.OtelPropagator;
import io.micrometer.tracing.otel.bridge.OtelTracer;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OutboxPublisherTest {

    @Mock
    private OutboxEventRepository outboxEventRepository;

    @Mock
    private KafkaTemplate<String, String> kafkaTemplate;

    private OutboxPublisher outboxPublisher;

    // 운영과 같은 OpenTelemetry 구현체 + W3C 전파 방식의 실제 tracer
    // 종료된 span은 메모리 exporter로 받아 부모·오류 상태·종료 여부를 확인한다
    private SdkTracerProvider tracerProvider;
    private InMemorySpanExporter spanExporter;
    private Tracer tracer;

    private SimpleMeterRegistry meterRegistry;

    @BeforeEach
    void setUp() {
        ZoneId zone = ClockConfig.ZONE;
        Clock clock = Clock.fixed(FixedClockConfig.NOW.atZone(zone).toInstant(), zone);
        spanExporter = InMemorySpanExporter.create();
        tracerProvider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(spanExporter))
                .build();
        io.opentelemetry.api.trace.Tracer otelTracer = tracerProvider.get("test");
        tracer = new OtelTracer(otelTracer, new OtelCurrentTraceContext(), event -> { });
        OtelPropagator propagator = new OtelPropagator(
                ContextPropagators.create(W3CTraceContextPropagator.getInstance()), otelTracer);
        meterRegistry = new SimpleMeterRegistry();
        outboxPublisher = new OutboxPublisher(outboxEventRepository, kafkaTemplate, clock,
                tracer, propagator, new OutboxPublishMetrics(meterRegistry));
    }

    @AfterEach
    void tearDown() {
        tracerProvider.close();
    }

    @Test
    void 발행에_성공하면_고정된_시각으로_발행_완료를_기록한다() {
        OutboxEvent event = outboxEvent("SlotHeld");
        when(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc()).thenReturn(List.of(event));
        when(kafkaTemplate.send(any(ProducerRecord.class))).thenReturn(success());

        outboxPublisher.publish();

        verify(outboxEventRepository).markPublished(event.getId(), FixedClockConfig.NOW);
        verify(outboxEventRepository, never()).increaseRetryCount(any(), any());
    }

    @Test
    void 발행에_실패하면_재시도_횟수를_올리고_뒤_이벤트는_보내지_않는다() {
        OutboxEvent first = outboxEvent("SlotHeld");
        OutboxEvent second = outboxEvent("HoldExpired");
        when(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc()).thenReturn(List.of(first, second));
        when(kafkaTemplate.send(any(ProducerRecord.class)))
                .thenReturn(CompletableFuture.failedFuture(new RuntimeException("브로커 응답 없음")));

        outboxPublisher.publish();

        verify(kafkaTemplate, times(1)).send(any(ProducerRecord.class));
        verify(outboxEventRepository).increaseRetryCount(first.getId(), FixedClockConfig.NOW);
        verify(outboxEventRepository, never()).markPublished(any(), any());
    }

    @Test
    void 레코드에_토픽_키_값과_eventId_eventType_헤더를_담아_보낸다() {
        OutboxEvent event = outboxEvent("SlotHeld");
        when(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc()).thenReturn(List.of(event));
        when(kafkaTemplate.send(any(ProducerRecord.class))).thenReturn(success());

        outboxPublisher.publish();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<ProducerRecord<String, String>> captor = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(kafkaTemplate).send(captor.capture());
        ProducerRecord<String, String> record = captor.getValue();

        assertThat(record.topic()).isEqualTo("slot-results");
        assertThat(record.key()).isEqualTo(event.getMessageKey());
        assertThat(record.value()).isEqualTo(event.getPayload());
        assertThat(header(record, "eventId")).isEqualTo(event.getId().toString());
        assertThat(header(record, "eventType")).isEqualTo("SlotHeld");
    }

    @Test
    void 저장_시점의_traceparent가_있으면_같은_traceId로_발행한다() {
        String traceId = "4bf92f3577b34da6a3ce929d0e0e4736";
        OutboxEvent event = outboxEvent("SlotHeld");
        event.assignTraceParent("00-" + traceId + "-00f067aa0ba902b7-01");
        when(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc()).thenReturn(List.of(event));

        AtomicReference<String> traceIdWhenSending = new AtomicReference<>();
        when(kafkaTemplate.send(any(ProducerRecord.class))).thenAnswer(invocation -> {
            traceIdWhenSending.set(tracer.currentSpan().context().traceId());
            return success();
        });

        outboxPublisher.publish();

        assertThat(traceIdWhenSending.get()).isEqualTo(traceId);
        assertThat(tracer.currentSpan()).isNull();   // 발행 후 span 범위를 닫는다
    }

    // ---------- 스케줄러 실행 span 안에서의 부모 결정 ----------
    // 실제 실행에서는 @Scheduled Observation이 만든 "task outboxPublisher.publish" span이 현재 span이다.
    // 이 span은 Tempo로 보내지 않으므로(InfrastructureSpanExportingPredicate) 발행 span이 그 자식이 되면 부모 없는 조각이 된다.

    @Test
    void traceparent가_없으면_스케줄러_span의_자식이_아니라_새_trace의_루트로_발행한다() {
        OutboxEvent event = outboxEvent("HoldExpired");
        when(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc()).thenReturn(List.of(event));
        AtomicReference<Span> spanWhenSending = new AtomicReference<>();
        when(kafkaTemplate.send(any(ProducerRecord.class))).thenAnswer(invocation -> {
            spanWhenSending.set(tracer.currentSpan());
            return success();
        });

        Span task = publishInsideSchedulerSpan();

        SpanData publish = publishSpan();
        assertThat(publish.getParentSpanContext().isValid()).isFalse();
        assertThat(publish.getTraceId()).isNotEqualTo(task.context().traceId());
        assertThat(spanWhenSending.get().context().spanId()).isEqualTo(publish.getSpanId());   // Kafka 헤더도 새 trace로 전파
        verify(outboxEventRepository).markPublished(event.getId(), FixedClockConfig.NOW);
    }

    @Test
    void 형식이_잘못된_traceparent도_스케줄러_span을_부모로_삼지_않는다() {
        OutboxEvent event = outboxEvent("SlotHeld");
        event.assignTraceParent("00-잘못된-traceparent-값");
        when(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc()).thenReturn(List.of(event));
        when(kafkaTemplate.send(any(ProducerRecord.class))).thenReturn(success());

        Span task = publishInsideSchedulerSpan();

        SpanData publish = publishSpan();
        assertThat(publish.getParentSpanContext().isValid()).isFalse();
        assertThat(publish.getTraceId()).isNotEqualTo(task.context().traceId());
    }

    @Test
    void 유효한_traceparent는_스케줄러_span_안에서도_저장된_trace를_잇는다() {
        String traceId = "4bf92f3577b34da6a3ce929d0e0e4736";
        OutboxEvent event = outboxEvent("SlotHeld");
        event.assignTraceParent("00-" + traceId + "-00f067aa0ba902b7-01");
        when(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc()).thenReturn(List.of(event));
        when(kafkaTemplate.send(any(ProducerRecord.class))).thenReturn(success());

        publishInsideSchedulerSpan();

        SpanData publish = publishSpan();
        assertThat(publish.getTraceId()).isEqualTo(traceId);
        assertThat(publish.getParentSpanId()).isEqualTo("00f067aa0ba902b7");
    }

    @Test
    void 샘플링되지_않은_traceparent는_span을_기록하지_않고_같은_trace_context만_전파한다() {
        String traceId = "4bf92f3577b34da6a3ce929d0e0e4736";
        OutboxEvent event = outboxEvent("SlotHeld");
        event.assignTraceParent("00-" + traceId + "-00f067aa0ba902b7-00");   // flags 00 = 샘플링 안 됨
        when(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc()).thenReturn(List.of(event));
        AtomicReference<Span> spanWhenSending = new AtomicReference<>();
        when(kafkaTemplate.send(any(ProducerRecord.class))).thenAnswer(invocation -> {
            spanWhenSending.set(tracer.currentSpan());
            return success();
        });

        publishInsideSchedulerSpan();

        assertThat(spanExporter.getFinishedSpanItems()).noneMatch(s -> s.getName().equals("outbox publish"));
        assertThat(spanWhenSending.get().context().traceId()).isEqualTo(traceId);
        assertThat(spanWhenSending.get().context().sampled()).isFalse();   // 다음 서비스도 기록하지 않도록 그대로 전파
        verify(outboxEventRepository).markPublished(event.getId(), FixedClockConfig.NOW);
    }

    // 스케줄러 실행 span을 현재 span으로 둔 채 발행하고, 발행 뒤에도 그 span이 현재 span으로 복원되는지 확인한다
    private Span publishInsideSchedulerSpan() {
        Span task = tracer.nextSpan().name("task outboxPublisher.publish").start();
        try (Tracer.SpanInScope ignored = tracer.withSpan(task)) {
            outboxPublisher.publish();
            assertThat(tracer.currentSpan().context().spanId()).isEqualTo(task.context().spanId());
        } finally {
            task.end();
        }
        return task;
    }

    private SpanData publishSpan() {
        return spanExporter.getFinishedSpanItems().stream()
                .filter(span -> span.getName().equals("outbox publish"))
                .findFirst().orElseThrow();
    }

    @Test
    void 발행에_성공하면_원인_명령의_occurredAt부터_발행까지_체류_시간을_기록한다() {
        OutboxEvent event = outboxEvent("SlotHeld", FixedClockConfig.NOW.minusNanos(800_000_000));
        when(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc()).thenReturn(List.of(event));
        when(kafkaTemplate.send(any(ProducerRecord.class))).thenReturn(success());

        outboxPublisher.publish();

        Timer timer = meterRegistry.find(OutboxPublishMetrics.DWELL).tag("type", "SlotHeld").timer();
        assertThat(timer).isNotNull();
        assertThat(timer.count()).isEqualTo(1);
        assertThat(timer.totalTime(TimeUnit.MILLISECONDS)).isEqualTo(800);
    }

    @Test
    void 발행에_성공하면_created_at부터_발행까지_Outbox_대기_시간을_기록한다() {
        OutboxEvent event = outboxEvent("HoldExpired", null, FixedClockConfig.NOW.minusNanos(300_000_000));
        when(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc()).thenReturn(List.of(event));
        when(kafkaTemplate.send(any(ProducerRecord.class))).thenReturn(success());

        outboxPublisher.publish();

        Timer timer = meterRegistry.find(OutboxPublishMetrics.WAIT).tag("type", "HoldExpired").timer();
        assertThat(timer).isNotNull();
        assertThat(timer.count()).isEqualTo(1);
        assertThat(timer.totalTime(TimeUnit.MILLISECONDS)).isEqualTo(300);
    }

    @Test
    void 원인_명령이_없는_이벤트는_체류_시간을_기록하지_않는다() {
        OutboxEvent event = outboxEvent("HoldExpired");
        when(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc()).thenReturn(List.of(event));
        when(kafkaTemplate.send(any(ProducerRecord.class))).thenReturn(success());

        outboxPublisher.publish();

        assertThat(meterRegistry.find(OutboxPublishMetrics.DWELL).timer()).isNull();
    }

    @Test
    void 발행에_실패하면_체류_시간을_기록하지_않는다() {
        OutboxEvent event = outboxEvent("SlotHeld", FixedClockConfig.NOW.minusSeconds(1));
        when(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc()).thenReturn(List.of(event));
        when(kafkaTemplate.send(any(ProducerRecord.class)))
                .thenReturn(CompletableFuture.failedFuture(new RuntimeException("브로커 응답 없음")));

        outboxPublisher.publish();

        assertThat(meterRegistry.find(OutboxPublishMetrics.DWELL).timer()).isNull();
        assertThat(meterRegistry.find(OutboxPublishMetrics.WAIT).timer()).isNull();
    }

    @Test
    void 꽉_찬_묶음을_모두_보내면_쉬지_않고_다음_묶음을_보낸다() {
        List<OutboxEvent> full = outboxEvents(OutboxPublisher.BATCH_SIZE);
        List<OutboxEvent> rest = outboxEvents(3);
        when(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc()).thenReturn(full, rest);
        when(kafkaTemplate.send(any(ProducerRecord.class))).thenReturn(success());

        outboxPublisher.publish();

        verify(outboxEventRepository, times(2)).findTop100ByPublishedAtIsNullOrderByCreatedAtAsc();
        verify(kafkaTemplate, times(OutboxPublisher.BATCH_SIZE + 3)).send(any(ProducerRecord.class));
    }

    @Test
    void 덜_찬_묶음을_보내면_회차를_끝낸다() {
        when(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc())
                .thenReturn(outboxEvents(OutboxPublisher.BATCH_SIZE - 1));
        when(kafkaTemplate.send(any(ProducerRecord.class))).thenReturn(success());

        outboxPublisher.publish();

        verify(outboxEventRepository, times(1)).findTop100ByPublishedAtIsNullOrderByCreatedAtAsc();
    }

    @Test
    void 읽은_이벤트가_없으면_발행하지_않고_회차를_끝낸다() {
        when(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc()).thenReturn(List.of());

        outboxPublisher.publish();

        verify(outboxEventRepository, times(1)).findTop100ByPublishedAtIsNullOrderByCreatedAtAsc();
        verify(kafkaTemplate, never()).send(any(ProducerRecord.class));
    }

    @Test
    void 꽉_찬_묶음이_계속_있어도_한_회차에_최대_묶음_수까지만_보낸다() {
        when(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc())
                .thenAnswer(invocation -> outboxEvents(OutboxPublisher.BATCH_SIZE));
        when(kafkaTemplate.send(any(ProducerRecord.class))).thenReturn(success());

        outboxPublisher.publish();

        verify(outboxEventRepository, times(OutboxPublisher.MAX_BATCHES_PER_RUN))
                .findTop100ByPublishedAtIsNullOrderByCreatedAtAsc();
        verify(kafkaTemplate, times(OutboxPublisher.BATCH_SIZE * OutboxPublisher.MAX_BATCHES_PER_RUN))
                .send(any(ProducerRecord.class));
    }

    @Test
    void 꽉_찬_묶음_중간에_발행이_실패하면_다음_묶음을_읽지_않고_회차를_끝낸다() {
        List<OutboxEvent> full = outboxEvents(OutboxPublisher.BATCH_SIZE);
        when(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc()).thenReturn(full);
        when(kafkaTemplate.send(any(ProducerRecord.class)))
                .thenReturn(success())
                .thenReturn(CompletableFuture.failedFuture(new RuntimeException("브로커 응답 없음")));

        outboxPublisher.publish();

        verify(outboxEventRepository, times(1)).findTop100ByPublishedAtIsNullOrderByCreatedAtAsc();
        verify(kafkaTemplate, times(2)).send(any(ProducerRecord.class));
        verify(outboxEventRepository).markPublished(full.get(0).getId(), FixedClockConfig.NOW);
        verify(outboxEventRepository).increaseRetryCount(full.get(1).getId(), FixedClockConfig.NOW);
    }

    @Test
    void 앞_건의_ack를_기다리지_않고_묶음을_모두_보낸_뒤_결과를_확인한다() {
        List<OutboxEvent> events = outboxEvents(3);
        when(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc()).thenReturn(events);

        // 세 건을 모두 보낸 뒤에야 ack가 온다. 앞 건의 ack를 기다렸다가 뒤 건을 보내면 첫 ack가 오지 않아 실패한다
        List<CompletableFuture<SendResult<String, String>>> acks = new ArrayList<>();
        when(kafkaTemplate.send(any(ProducerRecord.class))).thenAnswer(invocation -> {
            CompletableFuture<SendResult<String, String>> ack = new CompletableFuture<>();
            acks.add(ack);
            if (acks.size() == events.size()) {
                acks.forEach(a -> a.complete(null));
            }
            return ack;
        });

        outboxPublisher.publish();

        verify(kafkaTemplate, times(3)).send(any(ProducerRecord.class));
        events.forEach(e -> verify(outboxEventRepository).markPublished(e.getId(), FixedClockConfig.NOW));
        verify(outboxEventRepository, never()).increaseRetryCount(any(), any());
    }

    @Test
    void 중간_건의_ack가_실패하면_그_앞까지만_발행_완료로_표시하고_뒤_건은_보냈어도_표시하지_않는다() {
        List<OutboxEvent> events = outboxEvents(3);
        when(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc()).thenReturn(events);

        // 두 번째 건은 보낼 때는 아직 결과가 없고, 세 건을 모두 보낸 뒤 실패한다. 세 번째 건은 성공한다
        CompletableFuture<SendResult<String, String>> second = new CompletableFuture<>();
        when(kafkaTemplate.send(any(ProducerRecord.class)))
                .thenReturn(success())
                .thenReturn(second)
                .thenAnswer(invocation -> {
                    second.completeExceptionally(new RuntimeException("브로커 응답 없음"));
                    return success();
                });

        outboxPublisher.publish();

        verify(kafkaTemplate, times(3)).send(any(ProducerRecord.class));
        verify(outboxEventRepository).markPublished(events.get(0).getId(), FixedClockConfig.NOW);
        verify(outboxEventRepository).increaseRetryCount(events.get(1).getId(), FixedClockConfig.NOW);
        verify(outboxEventRepository, never()).markPublished(events.get(2).getId(), FixedClockConfig.NOW);
    }

    @Test
    void 보내는_순간_예외가_나면_재시도_횟수를_올리고_뒤_이벤트는_보내지_않는다() {
        List<OutboxEvent> events = outboxEvents(3);
        when(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc()).thenReturn(events);
        when(kafkaTemplate.send(any(ProducerRecord.class)))
                .thenReturn(success())
                .thenThrow(new RuntimeException("직렬화 실패"));

        outboxPublisher.publish();

        verify(kafkaTemplate, times(2)).send(any(ProducerRecord.class));
        verify(outboxEventRepository).markPublished(events.get(0).getId(), FixedClockConfig.NOW);
        verify(outboxEventRepository).increaseRetryCount(events.get(1).getId(), FixedClockConfig.NOW);
        verify(outboxEventRepository, never()).markPublished(events.get(2).getId(), FixedClockConfig.NOW);
    }

    @Test
    void ack가_오기_전에는_span을_열어_두고_ack가_오면_닫는다() {
        OutboxEvent event = outboxEvent("SlotHeld");
        event.assignTraceParent("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01");
        when(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc()).thenReturn(List.of(event));

        AtomicReference<Span> spanWhenSending = new AtomicReference<>();
        when(kafkaTemplate.send(any(ProducerRecord.class))).thenAnswer(invocation -> {
            spanWhenSending.set(tracer.currentSpan());
            return success();
        });

        outboxPublisher.publish();

        assertThat(spanWhenSending.get()).isNotNull();
        assertThat(tracer.currentSpan()).isNull();   // 보내는 동안만 현재 범위로 둔다
        verify(outboxEventRepository).markPublished(event.getId(), FixedClockConfig.NOW);
    }

    @Test
    void 저장된_traceparent의_span을_부모로_outbox_publish_span을_만들고_ack가_오면_종료한다() {
        String traceId = "4bf92f3577b34da6a3ce929d0e0e4736";
        String parentSpanId = "00f067aa0ba902b7";
        OutboxEvent event = outboxEvent("SlotHeld");
        event.assignTraceParent("00-" + traceId + "-" + parentSpanId + "-01");
        when(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc()).thenReturn(List.of(event));
        when(kafkaTemplate.send(any(ProducerRecord.class))).thenReturn(success());

        outboxPublisher.publish();

        List<SpanData> ended = spanExporter.getFinishedSpanItems();
        assertThat(ended).hasSize(1);
        SpanData span = ended.getFirst();
        assertThat(span.getName()).isEqualTo("outbox publish");
        assertThat(span.getTraceId()).isEqualTo(traceId);
        assertThat(span.getParentSpanId()).isEqualTo(parentSpanId);
        assertThat(span.getStatus().getStatusCode()).isNotEqualTo(StatusCode.ERROR);
        assertThat(Context.current()).isSameAs(Context.root());   // 발행 후 스레드에 trace context가 남지 않는다
    }

    @Test
    void ack가_실패하면_span에_오류를_기록하고_종료한_뒤_재시도_횟수를_올린다() {
        OutboxEvent event = outboxEvent("SlotHeld");
        event.assignTraceParent("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01");
        when(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc()).thenReturn(List.of(event));
        when(kafkaTemplate.send(any(ProducerRecord.class)))
                .thenReturn(CompletableFuture.failedFuture(new RuntimeException("브로커 응답 없음")));

        outboxPublisher.publish();

        List<SpanData> ended = spanExporter.getFinishedSpanItems();
        assertThat(ended).hasSize(1);
        assertThat(ended.getFirst().getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
        verify(outboxEventRepository).increaseRetryCount(event.getId(), FixedClockConfig.NOW);
        verify(outboxEventRepository, never()).markPublished(any(), any());
        assertThat(Context.current()).isSameAs(Context.root());
    }

    @Test
    void 저장된_traceparent가_형식에_맞지_않으면_새_trace로_발행하고_발행은_정상_처리한다() {
        OutboxEvent event = outboxEvent("SlotHeld");
        event.assignTraceParent("00-잘못된-traceparent-값");
        when(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc()).thenReturn(List.of(event));

        AtomicReference<Span> spanWhenSending = new AtomicReference<>();
        when(kafkaTemplate.send(any(ProducerRecord.class))).thenAnswer(invocation -> {
            spanWhenSending.set(tracer.currentSpan());
            return success();
        });

        outboxPublisher.publish();

        assertThat(spanWhenSending.get()).isNotNull();
        SpanData span = spanExporter.getFinishedSpanItems().getFirst();
        assertThat(span.getParentSpanContext().isValid()).isFalse();   // 복원할 부모가 없으니 새 trace의 루트가 된다
        verify(outboxEventRepository).markPublished(event.getId(), FixedClockConfig.NOW);
        assertThat(Context.current()).isSameAs(Context.root());
    }

    // ---------- 종료 직전 발행 (SmartLifecycle) ----------

    @Test
    void 종료_단계는_스케줄러_정지_뒤_Eureka_등록_해제_앞이다() {
        assertThat(outboxPublisher.getPhase())
                .isLessThan(Integer.MAX_VALUE / 2)   // ThreadPoolTaskScheduler 기본 phase보다 늦게 멈춘다
                .isGreaterThan(0);                   // Eureka 등록 해제(phase 0)보다 먼저 멈춘다
    }

    @Test
    void 종료하면_남은_이벤트를_비어질_때까지_발행한다() {
        List<OutboxEvent> full = outboxEvents(OutboxPublisher.BATCH_SIZE);
        List<OutboxEvent> rest = outboxEvents(3);
        when(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc()).thenReturn(full, rest);
        when(kafkaTemplate.send(any(ProducerRecord.class))).thenReturn(success());
        outboxPublisher.start();

        outboxPublisher.stop();

        verify(kafkaTemplate, times(OutboxPublisher.BATCH_SIZE + 3)).send(any(ProducerRecord.class));
        rest.forEach(e -> verify(outboxEventRepository).markPublished(e.getId(), FixedClockConfig.NOW));
        assertThat(outboxPublisher.isRunning()).isFalse();
    }

    @Test
    void 종료_직전_발행은_한_회차_최대_묶음_수를_넘어도_계속_보낸다() {
        // 꽉 찬 묶음이 MAX_BATCHES_PER_RUN번 이어진 뒤 마지막 1건
        AtomicInteger reads = new AtomicInteger();
        when(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc()).thenAnswer(invocation ->
                outboxEvents(reads.incrementAndGet() <= OutboxPublisher.MAX_BATCHES_PER_RUN ? OutboxPublisher.BATCH_SIZE : 1));
        when(kafkaTemplate.send(any(ProducerRecord.class))).thenReturn(success());

        outboxPublisher.stop();

        verify(outboxEventRepository, times(OutboxPublisher.MAX_BATCHES_PER_RUN + 1))
                .findTop100ByPublishedAtIsNullOrderByCreatedAtAsc();
    }

    @Test
    void 종료_직전_발행이_실패하면_멈추고_예외_없이_종료를_계속한다() {
        List<OutboxEvent> events = outboxEvents(2);
        when(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc()).thenReturn(events);
        when(kafkaTemplate.send(any(ProducerRecord.class)))
                .thenReturn(CompletableFuture.failedFuture(new RuntimeException("브로커 응답 없음")));

        outboxPublisher.stop();

        verify(outboxEventRepository, times(1)).findTop100ByPublishedAtIsNullOrderByCreatedAtAsc();
        verify(outboxEventRepository).increaseRetryCount(events.get(0).getId(), FixedClockConfig.NOW);
        verify(outboxEventRepository, never()).markPublished(any(), any());
    }

    @Test
    void 종료_직전_발행에서_DB_예외가_나도_종료를_막지_않는다() {
        when(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc())
                .thenThrow(new RuntimeException("DB 연결 종료"));

        outboxPublisher.stop();

        verify(kafkaTemplate, never()).send(any(ProducerRecord.class));
    }

    @Test
    void 종료_직전_발행은_ack가_오지_않으면_제한_시간에서_멈춘다() {
        OutboxEvent event = outboxEvent("SlotHeld");
        when(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc()).thenReturn(List.of(event));
        when(kafkaTemplate.send(any(ProducerRecord.class))).thenReturn(new CompletableFuture<>());   // ack가 오지 않음
        outboxPublisher.setShutdownFlushTimeoutMs(200);

        long startedAt = System.nanoTime();
        outboxPublisher.stop();
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);

        assertThat(elapsedMs).isLessThan(2_000);   // 평소 ack 대기(15초)가 아니라 종료 제한 시간 안에서 끝난다
        verify(outboxEventRepository).increaseRetryCount(event.getId(), FixedClockConfig.NOW);
        verify(outboxEventRepository, never()).markPublished(any(), any());
    }

    @Test
    void 진행_중인_스케줄_회차가_끝난_뒤에_종료_직전_발행을_시작한다() throws Exception {
        OutboxEvent first = outboxEvent("SlotHeld");
        OutboxEvent second = outboxEvent("HoldExpired");
        CompletableFuture<SendResult<String, String>> firstAck = new CompletableFuture<>();
        CompletableFuture<Void> sending = new CompletableFuture<>();
        when(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc())
                .thenReturn(List.of(first), List.of(second));
        when(kafkaTemplate.send(any(ProducerRecord.class)))
                .thenAnswer(invocation -> {
                    sending.complete(null);
                    return firstAck;
                })
                .thenReturn(success());

        // 스케줄 회차가 첫 이벤트의 ack를 기다리는 동안 종료를 시작한다
        CompletableFuture<Void> scheduled = CompletableFuture.runAsync(outboxPublisher::publish);
        sending.get(5, TimeUnit.SECONDS);
        CompletableFuture<Void> stopping = CompletableFuture.runAsync(outboxPublisher::stop);

        Thread.sleep(100);
        assertThat(stopping).isNotDone();   // 회차가 끝날 때까지 기다린다 (같은 이벤트를 동시에 읽지 않는다)
        verify(outboxEventRepository, times(1)).findTop100ByPublishedAtIsNullOrderByCreatedAtAsc();

        firstAck.complete(null);
        scheduled.get(5, TimeUnit.SECONDS);
        stopping.get(5, TimeUnit.SECONDS);

        verify(outboxEventRepository).markPublished(first.getId(), FixedClockConfig.NOW);
        verify(outboxEventRepository).markPublished(second.getId(), FixedClockConfig.NOW);
    }

    private List<OutboxEvent> outboxEvents(int count) {
        return IntStream.range(0, count).mapToObj(i -> outboxEvent("SlotHeld")).toList();
    }

    private OutboxEvent outboxEvent(String eventType, LocalDateTime sourceOccurredAt) {
        return outboxEvent(eventType, sourceOccurredAt, FixedClockConfig.NOW);
    }

    private OutboxEvent outboxEvent(String eventType, LocalDateTime sourceOccurredAt, LocalDateTime createdAt) {
        UUID slotId = UUID.randomUUID();
        return OutboxEvent.create(UUID.randomUUID(), "SLOT", slotId, "slot-results",
                slotId.toString(), eventType, "{\"slotId\":\"" + slotId + "\"}", sourceOccurredAt, createdAt);
    }

    private OutboxEvent outboxEvent(String eventType) {
        UUID slotId = UUID.randomUUID();
        return OutboxEvent.create(UUID.randomUUID(), "SLOT", slotId, "slot-results",
                slotId.toString(), eventType, "{\"slotId\":\"" + slotId + "\"}", FixedClockConfig.NOW);
    }

    private CompletableFuture<SendResult<String, String>> success() {
        return CompletableFuture.completedFuture(null);
    }

    private String header(ProducerRecord<String, String> record, String key) {
        return new String(record.headers().lastHeader(key).value(), StandardCharsets.UTF_8);
    }
}
