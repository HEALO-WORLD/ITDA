package healoworld.referral_service.global.outbox;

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
import org.apache.kafka.common.header.Header;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * Outbox 릴레이(OutboxPublisher) 단위 테스트.
 * <p>
 * - 미발행 이벤트를 저장 순서대로 보내고, 브로커 응답을 받은 것만 발행 완료로 기록한다
 * - 발행이 실패하면 재시도 횟수만 올리고 그 회차를 멈춰, 뒤 이벤트가 앞 이벤트보다 먼저 나가지 않게 한다
 *   (Kafka 중지 중 생성한 의뢰는 미발행으로 남았다가 재기동 후 순서대로 발행된다: SIT_012-2·3)
 * - 저장 시점의 traceparent가 있으면 같은 trace 안에서 발행한다
 * - Tracer는 운영과 같은 OpenTelemetry 구현을 써서 trace 이어짐을 확인한다 (OutboxTraceListenerTest와 같은 구성)
 *   종료된 span은 메모리 exporter로 받아 부모·오류 상태·종료 여부를 확인한다
 */
class OutboxPublisherTest {

    private OutboxEventRepository outboxEventRepository;
    private KafkaTemplate<String, String> kafkaTemplate;
    private SdkTracerProvider tracerProvider;
    private InMemorySpanExporter spanExporter;
    private Tracer tracer;
    private SimpleMeterRegistry meterRegistry;
    private OutboxPublisher publisher;

    // send가 불릴 때의 현재 span (발행이 어느 trace 안에서 일어났는지)
    private final List<Span> spansAtSend = new ArrayList<>();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        outboxEventRepository = mock(OutboxEventRepository.class);
        kafkaTemplate = mock(KafkaTemplate.class);
        spanExporter = InMemorySpanExporter.create();
        tracerProvider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(spanExporter))
                .build();
        io.opentelemetry.api.trace.Tracer otelTracer = tracerProvider.get("test");
        tracer = new OtelTracer(otelTracer, new OtelCurrentTraceContext(), event -> { });
        OtelPropagator propagator = new OtelPropagator(
                ContextPropagators.create(W3CTraceContextPropagator.getInstance()), otelTracer);
        meterRegistry = new SimpleMeterRegistry();
        publisher = new OutboxPublisher(outboxEventRepository, kafkaTemplate, tracer, propagator,
                new OutboxPublishMetrics(meterRegistry));
    }

    @AfterEach
    void tearDown() {
        tracerProvider.close();
    }

    @Test
    @DisplayName("미발행 이벤트가 없으면 아무것도 보내지 않는다")
    void noPendingEvents() {
        given(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc()).willReturn(List.of());

        publisher.publish();

        verify(kafkaTemplate, never()).send(any(ProducerRecord.class));
        verify(outboxEventRepository, never()).markPublished(any(), any());
    }

    @Test
    @DisplayName("미발행 이벤트를 조회 순서대로 모두 보낸 뒤, 브로커 응답을 같은 순서로 확인하며 발행 완료로 기록한다")
    void publishesInOrderAndMarksEach() {
        OutboxEvent first = event("HoldRequested");
        OutboxEvent second = event("BookSlot");
        given(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc()).willReturn(List.of(first, second));
        brokerAccepts();

        publisher.publish();

        InOrder inOrder = inOrder(kafkaTemplate, outboxEventRepository);
        inOrder.verify(kafkaTemplate).send(recordOf(first));
        inOrder.verify(kafkaTemplate).send(recordOf(second));
        inOrder.verify(outboxEventRepository).markPublished(eq(first.getId()), any());
        inOrder.verify(outboxEventRepository).markPublished(eq(second.getId()), any());
        verify(outboxEventRepository, never()).increaseRetryCount(any(), any());
    }

    @Test
    @DisplayName("앞 이벤트의 브로커 응답을 기다리지 않고 묶음을 모두 보낸 뒤 결과를 확인한다")
    void sendsWholeBatchBeforeWaitingForAcks() {
        List<OutboxEvent> events = events(3);
        given(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc()).willReturn(events);
        // 세 건을 모두 보낸 뒤에야 응답이 온다. 앞 건의 응답을 기다렸다가 뒤 건을 보내면 첫 응답이 오지 않아 실패한다
        List<CompletableFuture<SendResult<String, String>>> acks = new ArrayList<>();
        given(kafkaTemplate.send(any(ProducerRecord.class))).willAnswer(inv -> {
            CompletableFuture<SendResult<String, String>> ack = new CompletableFuture<>();
            acks.add(ack);
            if (acks.size() == events.size()) {
                acks.forEach(a -> a.complete(null));
            }
            return ack;
        });

        publisher.publish();

        verify(kafkaTemplate, times(3)).send(any(ProducerRecord.class));
        events.forEach(e -> verify(outboxEventRepository).markPublished(eq(e.getId()), any()));
        verify(outboxEventRepository, never()).increaseRetryCount(any(), any());
    }

    @Test
    @DisplayName("중간 이벤트의 응답이 실패하면 그 앞까지만 발행 완료로 기록하고, 뒤 이벤트는 보냈어도 기록하지 않는다")
    void midBatchAckFailureMarksOnlyPreceding() {
        List<OutboxEvent> events = events(3);
        given(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc()).willReturn(events);
        // 두 번째 건은 보낼 때는 아직 결과가 없고, 세 건을 모두 보낸 뒤 실패한다. 세 번째 건은 성공한다
        CompletableFuture<SendResult<String, String>> second = new CompletableFuture<>();
        given(kafkaTemplate.send(any(ProducerRecord.class)))
                .willReturn(CompletableFuture.completedFuture(null))
                .willReturn(second)
                .willAnswer(inv -> {
                    second.completeExceptionally(new IllegalStateException("broker down"));
                    return CompletableFuture.completedFuture(null);
                });

        publisher.publish();

        verify(kafkaTemplate, times(3)).send(any(ProducerRecord.class));
        verify(outboxEventRepository).markPublished(eq(events.get(0).getId()), any());
        verify(outboxEventRepository).increaseRetryCount(eq(events.get(1).getId()), any());
        verify(outboxEventRepository, never()).markPublished(eq(events.get(2).getId()), any());
    }

    @Test
    @DisplayName("100건이 꽉 찬 묶음을 모두 보내면 쉬지 않고 다음 묶음을 보낸다")
    void fullBatchContinuesWithNextBatch() {
        List<OutboxEvent> full = events(OutboxPublisher.BATCH_SIZE);
        List<OutboxEvent> rest = events(3);
        given(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc()).willReturn(full, rest);
        brokerAccepts();

        publisher.publish();

        verify(outboxEventRepository, times(2)).findTop100ByPublishedAtIsNullOrderByCreatedAtAsc();
        verify(kafkaTemplate, times(OutboxPublisher.BATCH_SIZE + 3)).send(any(ProducerRecord.class));
    }

    @Test
    @DisplayName("덜 찬 묶음을 보내면 회차를 끝낸다")
    void partialBatchEndsRound() {
        given(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc())
                .willReturn(events(OutboxPublisher.BATCH_SIZE - 1));
        brokerAccepts();

        publisher.publish();

        verify(outboxEventRepository, times(1)).findTop100ByPublishedAtIsNullOrderByCreatedAtAsc();
    }

    @Test
    @DisplayName("꽉 찬 묶음이 계속 있어도 한 회차에 최대 묶음 수까지만 보낸다 (다른 스케줄 작업이 기다리지 않게)")
    void stopsAtMaxBatchesPerRun() {
        given(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc())
                .willAnswer(inv -> events(OutboxPublisher.BATCH_SIZE));
        brokerAccepts();

        publisher.publish();

        verify(outboxEventRepository, times(OutboxPublisher.MAX_BATCHES_PER_RUN))
                .findTop100ByPublishedAtIsNullOrderByCreatedAtAsc();
        verify(kafkaTemplate, times(OutboxPublisher.BATCH_SIZE * OutboxPublisher.MAX_BATCHES_PER_RUN))
                .send(any(ProducerRecord.class));
    }

    @Test
    @DisplayName("꽉 찬 묶음 중간에 발행이 실패하면 다음 묶음을 읽지 않고 회차를 끝낸다")
    void failureInFullBatchEndsRound() {
        List<OutboxEvent> full = events(OutboxPublisher.BATCH_SIZE);
        given(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc()).willReturn(full);
        given(kafkaTemplate.send(any(ProducerRecord.class)))
                .willReturn(CompletableFuture.completedFuture(null))
                .willReturn(CompletableFuture.failedFuture(new IllegalStateException("broker down")));

        publisher.publish();

        verify(outboxEventRepository, times(1)).findTop100ByPublishedAtIsNullOrderByCreatedAtAsc();
        verify(kafkaTemplate, times(2)).send(any(ProducerRecord.class));
        verify(outboxEventRepository).markPublished(eq(full.get(0).getId()), any());
        verify(outboxEventRepository).increaseRetryCount(eq(full.get(1).getId()), any());
    }

    @Test
    @DisplayName("메시지는 Outbox의 토픽·key·payload 그대로이고, eventId·eventType 헤더를 담는다")
    void recordCarriesTopicKeyPayloadAndHeaders() {
        OutboxEvent event = event("HoldRequested");
        given(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc()).willReturn(List.of(event));
        brokerAccepts();

        publisher.publish();

        ProducerRecord<String, String> record = sentRecords().getFirst();
        assertThat(record.topic()).isEqualTo("slot-commands");
        assertThat(record.key()).isEqualTo(event.getMessageKey());
        assertThat(record.value()).isEqualTo(event.getPayload());
        assertThat(header(record, "eventId")).isEqualTo(event.getId().toString());
        assertThat(header(record, "eventType")).isEqualTo("HoldRequested");
    }

    @Test
    @DisplayName("발행이 실패하면 재시도 횟수만 올리고 발행 완료로 기록하지 않으며, 뒤 이벤트는 이번 회차에 보내지 않는다")
    void failureStopsRoundAndIncreasesRetryCount() {
        OutboxEvent first = event("HoldRequested");
        OutboxEvent second = event("BookSlot");
        given(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc()).willReturn(List.of(first, second));
        given(kafkaTemplate.send(any(ProducerRecord.class)))
                .willReturn(CompletableFuture.failedFuture(new IllegalStateException("broker down")));

        publisher.publish();

        verify(kafkaTemplate, times(1)).send(any(ProducerRecord.class));
        verify(kafkaTemplate, never()).send(recordOf(second));
        verify(outboxEventRepository).increaseRetryCount(eq(first.getId()), any());
        verify(outboxEventRepository, never()).markPublished(any(), any());
    }

    @Test
    @DisplayName("send 호출 자체가 예외를 던져도(브로커 연결 실패 등) 같은 방식으로 회차를 멈추고 재시도 횟수를 올린다")
    void sendThrowingStopsRound() {
        OutboxEvent first = event("HoldRequested");
        OutboxEvent second = event("BookSlot");
        given(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc()).willReturn(List.of(first, second));
        given(kafkaTemplate.send(any(ProducerRecord.class))).willThrow(new IllegalStateException("metadata timeout"));

        publisher.publish();

        verify(outboxEventRepository).increaseRetryCount(eq(first.getId()), any());
        verify(outboxEventRepository, never()).markPublished(any(), any());
        verify(kafkaTemplate, never()).send(recordOf(second));
    }

    @Test
    @DisplayName("앞 이벤트를 보낸 뒤 send가 예외를 던지면 앞 이벤트만 발행 완료이고, 뒤 이벤트는 보내지 않는다")
    void sendThrowingAfterFirstMarksOnlyFirst() {
        List<OutboxEvent> events = events(3);
        given(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc()).willReturn(events);
        given(kafkaTemplate.send(any(ProducerRecord.class)))
                .willReturn(CompletableFuture.completedFuture(null))
                .willThrow(new IllegalStateException("serialization failed"));

        publisher.publish();

        verify(kafkaTemplate, times(2)).send(any(ProducerRecord.class));
        verify(outboxEventRepository).markPublished(eq(events.get(0).getId()), any());
        verify(outboxEventRepository).increaseRetryCount(eq(events.get(1).getId()), any());
        verify(outboxEventRepository, never()).markPublished(eq(events.get(2).getId()), any());
    }

    @Test
    @DisplayName("앞 이벤트가 성공하고 다음 이벤트가 실패하면 앞 이벤트만 발행 완료이고 실패한 이벤트부터 다음 회차에 다시 보낸다")
    void partialSuccessKeepsFailedForNextRound() {
        OutboxEvent first = event("HoldRequested");
        OutboxEvent second = event("BookSlot");
        OutboxEvent third = event("ReleaseSlot");
        given(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc())
                .willReturn(List.of(first, second, third))
                .willReturn(List.of(second, third));   // 다음 회차: 발행 완료된 첫 이벤트는 조회되지 않는다
        CompletableFuture<SendResult<String, String>> ok = CompletableFuture.completedFuture(null);
        given(kafkaTemplate.send(any(ProducerRecord.class)))
                .willReturn(ok)
                .willReturn(CompletableFuture.failedFuture(new IllegalStateException("broker down")))
                .willReturn(ok);

        publisher.publish();

        verify(outboxEventRepository).markPublished(eq(first.getId()), any());
        verify(outboxEventRepository).increaseRetryCount(eq(second.getId()), any());
        verify(kafkaTemplate, never()).send(recordOf(third));

        publisher.publish();   // 브로커 복구 후 다음 회차

        verify(outboxEventRepository).markPublished(eq(second.getId()), any());
        verify(outboxEventRepository).markPublished(eq(third.getId()), any());
        InOrder inOrder = inOrder(kafkaTemplate);
        inOrder.verify(kafkaTemplate).send(recordOf(first));
        inOrder.verify(kafkaTemplate, times(2)).send(recordOf(second));
        inOrder.verify(kafkaTemplate).send(recordOf(third));
    }

    @Test
    @DisplayName("저장 시점의 traceparent가 있으면 그 trace의 자식 span 안에서 발행해 같은 traceId를 잇는다")
    void publishesInsideOriginalTrace() {
        Span request = tracer.nextSpan().name("요청").start();
        request.end();
        OutboxEvent event = event("HoldRequested");
        event.assignTraceParent("00-" + request.context().traceId() + "-" + request.context().spanId() + "-01");
        given(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc()).willReturn(List.of(event));
        brokerAccepts();

        publisher.publish();

        assertThat(spansAtSend).singleElement().satisfies(span -> {
            assertThat(span).isNotNull();
            assertThat(span.context().traceId()).isEqualTo(request.context().traceId());
            assertThat(span.context().parentId()).isEqualTo(request.context().spanId());
        });
        // 발행이 끝나면 span을 닫아 현재 trace가 남지 않는다
        assertThat(tracer.currentSpan()).isNull();
    }

    // ---------- 스케줄러 실행 span 안에서의 부모 결정 ----------
    // 실제 실행에서는 @Scheduled Observation이 만든 "task outboxPublisher.publish" span이 현재 span이다.
    // 이 span은 Tempo로 보내지 않으므로(InfrastructureSpanExportingPredicate) 발행 span이 그 자식이 되면 부모 없는 조각이 된다.

    @Test
    @DisplayName("traceparent가 없으면 스케줄러 span의 자식이 아니라 새 trace의 루트 span으로 발행한다")
    void publishesAsNewRootWithoutTraceParent() {
        OutboxEvent event = event("HoldRequested");
        given(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc()).willReturn(List.of(event));
        brokerAccepts();

        Span task = publishInsideSchedulerSpan();

        SpanData publish = publishSpan();
        assertThat(publish.getParentSpanContext().isValid()).isFalse();
        assertThat(publish.getTraceId()).isNotEqualTo(task.context().traceId());
        assertThat(spansAtSend).singleElement()   // Kafka 헤더도 새 trace로 전파
                .satisfies(span -> assertThat(span.context().spanId()).isEqualTo(publish.getSpanId()));
        verify(outboxEventRepository).markPublished(eq(event.getId()), any());
    }

    @Test
    @DisplayName("형식이 잘못된 traceparent도 스케줄러 span을 부모로 삼지 않는다")
    void invalidTraceParentDoesNotAttachToSchedulerSpan() {
        OutboxEvent event = event("HoldRequested");
        event.assignTraceParent("00-잘못된-traceparent-값");
        given(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc()).willReturn(List.of(event));
        brokerAccepts();

        Span task = publishInsideSchedulerSpan();

        SpanData publish = publishSpan();
        assertThat(publish.getParentSpanContext().isValid()).isFalse();
        assertThat(publish.getTraceId()).isNotEqualTo(task.context().traceId());
    }

    @Test
    @DisplayName("유효한 traceparent는 스케줄러 span 안에서도 저장된 trace를 잇는다")
    void validTraceParentWinsOverSchedulerSpan() {
        String traceId = "4bf92f3577b34da6a3ce929d0e0e4736";
        OutboxEvent event = event("HoldRequested");
        event.assignTraceParent("00-" + traceId + "-00f067aa0ba902b7-01");
        given(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc()).willReturn(List.of(event));
        brokerAccepts();

        publishInsideSchedulerSpan();

        SpanData publish = publishSpan();
        assertThat(publish.getTraceId()).isEqualTo(traceId);
        assertThat(publish.getParentSpanId()).isEqualTo("00f067aa0ba902b7");
    }

    @Test
    @DisplayName("샘플링되지 않은 traceparent는 span을 기록하지 않고 같은 trace context만 전파한다")
    void unsampledTraceParentIsPropagatedWithoutRecording() {
        String traceId = "4bf92f3577b34da6a3ce929d0e0e4736";
        OutboxEvent event = event("HoldRequested");
        event.assignTraceParent("00-" + traceId + "-00f067aa0ba902b7-00");   // flags 00 = 샘플링 안 됨
        given(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc()).willReturn(List.of(event));
        brokerAccepts();

        publishInsideSchedulerSpan();

        assertThat(spanExporter.getFinishedSpanItems()).noneMatch(s -> s.getName().equals("outbox publish"));
        assertThat(spansAtSend).singleElement().satisfies(span -> {
            assertThat(span.context().traceId()).isEqualTo(traceId);
            assertThat(span.context().sampled()).isFalse();   // 다음 서비스도 기록하지 않도록 그대로 전파
        });
        verify(outboxEventRepository).markPublished(eq(event.getId()), any());
    }

    // 스케줄러 실행 span을 현재 span으로 둔 채 발행하고, 발행 뒤에도 그 span이 현재 span으로 복원되는지 확인한다
    private Span publishInsideSchedulerSpan() {
        Span task = tracer.nextSpan().name("task outboxPublisher.publish").start();
        try (Tracer.SpanInScope ignored = tracer.withSpan(task)) {
            publisher.publish();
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
    @DisplayName("저장된 traceparent의 span을 부모로 outbox publish span을 만들고, ack가 오면 종료해 스레드에 context를 남기지 않는다")
    void endsPublishSpanAfterAck() {
        String traceId = "4bf92f3577b34da6a3ce929d0e0e4736";
        String parentSpanId = "00f067aa0ba902b7";
        OutboxEvent event = event("HoldRequested");
        event.assignTraceParent("00-" + traceId + "-" + parentSpanId + "-01");
        given(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc()).willReturn(List.of(event));
        brokerAccepts();

        publisher.publish();

        assertThat(spanExporter.getFinishedSpanItems()).singleElement().satisfies(span -> {
            assertThat(span.getName()).isEqualTo("outbox publish");
            assertThat(span.getTraceId()).isEqualTo(traceId);
            assertThat(span.getParentSpanId()).isEqualTo(parentSpanId);
            assertThat(span.getStatus().getStatusCode()).isNotEqualTo(StatusCode.ERROR);
        });
        assertThat(Context.current()).isSameAs(Context.root());
    }

    @Test
    @DisplayName("ack가 실패하면 발행 span에 오류를 기록하고 종료한 뒤 재시도 횟수를 올린다")
    void marksPublishSpanErrorOnAckFailure() {
        OutboxEvent event = event("HoldRequested");
        event.assignTraceParent("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01");
        given(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc()).willReturn(List.of(event));
        given(kafkaTemplate.send(any(ProducerRecord.class)))
                .willReturn(CompletableFuture.failedFuture(new RuntimeException("브로커 응답 없음")));

        publisher.publish();

        List<SpanData> ended = spanExporter.getFinishedSpanItems();
        assertThat(ended).singleElement()
                .satisfies(span -> assertThat(span.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR));
        verify(outboxEventRepository).increaseRetryCount(eq(event.getId()), any());
        verify(outboxEventRepository, never()).markPublished(any(), any());
        assertThat(Context.current()).isSameAs(Context.root());
    }

    @Test
    @DisplayName("저장된 traceparent가 형식에 맞지 않으면 새 trace로 발행하고 발행은 정상 처리한다")
    void publishesInNewTraceWhenTraceParentInvalid() {
        OutboxEvent event = event("HoldRequested");
        event.assignTraceParent("00-잘못된-traceparent-값");
        given(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc()).willReturn(List.of(event));
        brokerAccepts();

        publisher.publish();

        assertThat(spansAtSend).singleElement().isNotNull();
        assertThat(spanExporter.getFinishedSpanItems()).singleElement()
                .satisfies(span -> assertThat(span.getParentSpanContext().isValid()).isFalse());
        verify(outboxEventRepository).markPublished(eq(event.getId()), any());
        assertThat(Context.current()).isSameAs(Context.root());
    }

    // ---------- 발행 대기 메트릭 ----------

    @Test
    @DisplayName("발행에 성공하면 이벤트 종류별로 Outbox 대기 시간을 한 번 기록한다")
    void recordsWaitOnSuccess() {
        OutboxEvent event = event("BookSlot");
        given(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc()).willReturn(List.of(event));
        brokerAccepts();

        publisher.publish();

        Timer timer = meterRegistry.find(OutboxPublishMetrics.WAIT).tag("type", "BookSlot").timer();
        assertThat(timer).isNotNull();
        assertThat(timer.count()).isEqualTo(1);
    }

    @Test
    @DisplayName("발행에 실패하면 Outbox 대기 시간을 기록하지 않는다")
    void doesNotRecordWaitOnFailure() {
        OutboxEvent event = event("BookSlot");
        given(outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc()).willReturn(List.of(event));
        given(kafkaTemplate.send(any(ProducerRecord.class)))
                .willReturn(CompletableFuture.failedFuture(new IllegalStateException("broker down")));

        publisher.publish();

        assertThat(meterRegistry.find(OutboxPublishMetrics.WAIT).timer()).isNull();
    }

    @Test
    @DisplayName("Outbox 대기 시간은 행 저장(created_at)부터 발행 완료까지이고, 음수면(시계 차이) 기록하지 않는다")
    void waitIsCreatedAtToPublishedAt() {
        OutboxPublishMetrics metrics = new OutboxPublishMetrics(meterRegistry);
        OutboxEvent event = event("HoldRequested");
        LocalDateTime createdAt = event.getCreatedAt();

        metrics.recordWait(event, createdAt.plusNanos(300_000_000));
        metrics.recordWait(event, createdAt.minusSeconds(1));

        Timer timer = meterRegistry.find(OutboxPublishMetrics.WAIT).tag("type", "HoldRequested").timer();
        assertThat(timer.count()).isEqualTo(1);
        assertThat(timer.totalTime(TimeUnit.MILLISECONDS)).isEqualTo(300);
    }

    // ---------- 도우미 ----------

    // 브로커가 모든 메시지를 받는다. send 시점의 현재 span을 기록한다
    private void brokerAccepts() {
        given(kafkaTemplate.send(any(ProducerRecord.class))).willAnswer(inv -> {
            spansAtSend.add(tracer.currentSpan());
            return CompletableFuture.completedFuture(null);
        });
    }

    @SuppressWarnings("unchecked")
    private List<ProducerRecord<String, String>> sentRecords() {
        ArgumentCaptor<ProducerRecord<String, String>> captor = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(kafkaTemplate, org.mockito.Mockito.atLeastOnce()).send(captor.capture());
        return captor.getAllValues();
    }

    // 이 Outbox 이벤트로 만든 메시지인지 (eventId 헤더로 구분)
    private static ProducerRecord<String, String> recordOf(OutboxEvent event) {
        return org.mockito.ArgumentMatchers.argThat(record -> record != null
                && event.getId().toString().equals(header(record, "eventId")));
    }

    private static String header(ProducerRecord<String, String> record, String name) {
        Header header = record.headers().lastHeader(name);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }

    private static List<OutboxEvent> events(int count) {
        return IntStream.range(0, count).mapToObj(i -> event("BookSlot")).toList();
    }

    private static OutboxEvent event(String eventType) {
        UUID slotId = UUID.randomUUID();
        return OutboxEvent.create(UUID.randomUUID(), "RESERVATION", UUID.randomUUID(), "slot-commands",
                slotId.toString(), eventType, "{\"slotId\":\"" + slotId + "\"}");
    }
}
