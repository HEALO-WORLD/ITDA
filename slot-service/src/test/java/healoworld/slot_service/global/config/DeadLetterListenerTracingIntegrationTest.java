package healoworld.slot_service.global.config;

import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.handler.DefaultTracingObservationHandler;
import io.micrometer.tracing.handler.PropagatingReceiverTracingObservationHandler;
import io.micrometer.tracing.handler.PropagatingSenderTracingObservationHandler;
import io.micrometer.tracing.otel.bridge.OtelCurrentTraceContext;
import io.micrometer.tracing.otel.bridge.OtelPropagator;
import io.micrometer.tracing.otel.bridge.OtelTracer;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.boot.kafka.autoconfigure.KafkaProperties;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.listener.ConcurrentMessageListenerContainer;
import org.springframework.kafka.listener.MessageListener;
import org.testcontainers.kafka.KafkaContainer;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * DLT 전용 리스너 컨테이너가 실제 브로커에서 DLT 레코드 헤더의 traceparent를 이어받아 consumer span을 만드는지 확인한다.
 * <p>
 * - 운영 KafkaConfig.deadLetterListenerContainerFactory()로 컨테이너를 만들고, 운영처럼 팩토리에 ApplicationContext를 넘겨
 *   컨테이너가 컨텍스트의 ObservationRegistry 빈을 찾아 쓰는 경로를 그대로 탄다
 * - Tracer는 운영과 같은 OpenTelemetry 구현 + W3C 전파를 쓰고, 종료된 span은 메모리 exporter로 받는다
 * - 리스너 본문은 실제 DeadLetterConsumer가 아니라 "처리 중 현재 trace와 MDC"를 기록하는 테스트용 리스너다 (DB 불필요)
 * - Docker가 필요하다 (Testcontainers Kafka, docker-compose와 같은 apache/kafka:4.4.0)
 */
class DeadLetterListenerTracingIntegrationTest {

    private static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:4.4.0");
    private static final Duration WAIT = Duration.ofSeconds(30);

    private SdkTracerProvider tracerProvider;
    private InMemorySpanExporter spanExporter;
    private Tracer tracer;
    private GenericApplicationContext applicationContext;
    private ConcurrentMessageListenerContainer<Object, Object> container;

    @BeforeAll
    static void startKafka() {
        KAFKA.start();
    }

    @AfterAll
    static void stopKafka() {
        KAFKA.stop();
    }

    @BeforeEach
    void setUp() {
        spanExporter = InMemorySpanExporter.create();
        tracerProvider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(spanExporter))
                .build();
        io.opentelemetry.api.trace.Tracer otelTracer = tracerProvider.get("test");
        tracer = new OtelTracer(otelTracer, new OtelCurrentTraceContext(), event -> { });
        OtelPropagator propagator = new OtelPropagator(
                ContextPropagators.create(W3CTraceContextPropagator.getInstance()), otelTracer);

        // Boot의 tracing 자동 구성과 같은 순서의 핸들러: 수신(헤더에서 부모 추출) → 발신 → 기본
        ObservationRegistry observationRegistry = ObservationRegistry.create();
        observationRegistry.observationConfig().observationHandler(
                new ObservationHandler.FirstMatchingCompositeObservationHandler(
                        new PropagatingReceiverTracingObservationHandler<>(tracer, propagator),
                        new PropagatingSenderTracingObservationHandler<>(tracer, propagator),
                        new DefaultTracingObservationHandler(tracer)));

        applicationContext = new GenericApplicationContext();
        applicationContext.registerBean(ObservationRegistry.class, () -> observationRegistry);
        applicationContext.refresh();
    }

    @AfterEach
    void tearDown() {
        if (container != null) {
            container.stop();
        }
        applicationContext.close();
        tracerProvider.close();
        MDC.clear();
    }

    @Test
    @DisplayName("observation이 켜져 있으면 DLT 레코드의 traceparent를 부모로 consumer span을 만들고, 처리 중 같은 traceId와 eventId MDC를 쓴다")
    void continuesTraceFromDltRecordHeader() throws Exception {
        String traceId = randomHex(32);
        String parentSpanId = randomHex(16);
        String eventId = UUID.randomUUID().toString();
        Captured captured = startListener(true);

        send(captured.topic, "00-" + traceId + "-" + parentSpanId + "-01", eventId);

        assertThat(captured.processed.await(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
        assertThat(captured.traceIdInListener.get()).isEqualTo(traceId);
        assertThat(captured.eventIdInMdc.get()).isEqualTo(eventId);

        SpanData consumerSpan = awaitConsumerSpan();
        assertThat(consumerSpan.getTraceId()).isEqualTo(traceId);
        assertThat(consumerSpan.getParentSpanId()).isEqualTo(parentSpanId);
        assertThat(consumerSpan.getName()).isEqualTo(captured.topic + " process");
    }

    @Test
    @DisplayName("observation 속성이 꺼져 있으면 DLT 소비에서 span을 만들지 않는다 (기본 팩토리와 같은 속성을 따른다)")
    void createsNoSpanWhenObservationDisabled() throws Exception {
        String eventId = UUID.randomUUID().toString();
        Captured captured = startListener(false);

        send(captured.topic, "00-" + randomHex(32) + "-" + randomHex(16) + "-01", eventId);

        assertThat(captured.processed.await(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
        assertThat(captured.traceIdInListener.get()).isEqualTo("none");
        // MDC 인터셉터는 observation 여부와 관계없이 연결된다
        assertThat(captured.eventIdInMdc.get()).isEqualTo(eventId);
        assertThat(spanExporter.getFinishedSpanItems()).isEmpty();
    }

    private Captured startListener(boolean observationEnabled) throws Exception {
        String topic = "slot-commands-dlt-" + UUID.randomUUID();
        createTopic(topic);

        KafkaProperties kafkaProperties = new KafkaProperties();
        kafkaProperties.getListener().setObservationEnabled(observationEnabled);
        KafkaConfig kafkaConfig = new KafkaConfig();
        ConcurrentKafkaListenerContainerFactory<Object, Object> factory = kafkaConfig.deadLetterListenerContainerFactory(
                consumerFactory(), kafkaProperties, kafkaConfig.mdcRecordInterceptor());
        // 운영에서는 Spring이 팩토리 빈 생성 시 넣어 주는 값이다. 컨테이너는 이 컨텍스트에서 ObservationRegistry를 찾는다
        factory.setApplicationContext(applicationContext);

        Captured captured = new Captured(topic);
        container = factory.createContainer(topic);
        container.setupMessageListener((MessageListener<Object, Object>) record -> {
            Span current = tracer.currentSpan();
            captured.traceIdInListener.set(current == null ? "none" : current.context().traceId());
            captured.eventIdInMdc.set(MDC.get("eventId"));
            captured.processed.countDown();
        });
        container.start();
        return captured;
    }

    private SpanData awaitConsumerSpan() throws InterruptedException {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (System.nanoTime() < deadline) {
            // span은 리스너가 끝난 뒤 닫히므로 리스너 완료 직후에는 아직 없을 수 있다
            List<SpanData> consumerSpans = spanExporter.getFinishedSpanItems().stream()
                    .filter(span -> span.getKind() == SpanKind.CONSUMER)
                    .toList();
            if (!consumerSpans.isEmpty()) {
                assertThat(consumerSpans).hasSize(1);
                return consumerSpans.getFirst();
            }
            Thread.sleep(50);
        }
        throw new AssertionError("consumer span이 " + WAIT + " 안에 종료되지 않았습니다. spans=" + spanExporter.getFinishedSpanItems());
    }

    private static DefaultKafkaConsumerFactory<Object, Object> consumerFactory() {
        return new DefaultKafkaConsumerFactory<>(Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                ConsumerConfig.GROUP_ID_CONFIG, "dlt-tracing-test-" + UUID.randomUUID(),
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false,
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class));
    }

    private static void createTopic(String topic) throws Exception {
        try (Admin admin = Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers()))) {
            admin.createTopics(List.of(new NewTopic(topic, 1, (short) 1))).all().get(WAIT.toSeconds(), TimeUnit.SECONDS);
        }
    }

    // DeadLetterPublishingRecoverer가 만든 DLT 레코드처럼 원본의 eventId·eventType과 DLT 발행 span의 traceparent를 담는다
    private static void send(String topic, String traceparent, String eventId) throws Exception {
        try (KafkaProducer<String, String> producer = new KafkaProducer<>(Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class))) {
            ProducerRecord<String, String> record = new ProducerRecord<>(topic, "slot-1", "{}");
            record.headers().add("traceparent", traceparent.getBytes(StandardCharsets.UTF_8));
            record.headers().add("eventId", eventId.getBytes(StandardCharsets.UTF_8));
            record.headers().add("eventType", "HoldRequested".getBytes(StandardCharsets.UTF_8));
            producer.send(record).get(WAIT.toSeconds(), TimeUnit.SECONDS);
        }
    }

    private static String randomHex(int length) {
        return UUID.randomUUID().toString().replace("-", "")
                .concat(UUID.randomUUID().toString().replace("-", ""))
                .substring(0, length);
    }

    private static final class Captured {
        private final String topic;
        private final CountDownLatch processed = new CountDownLatch(1);
        private final AtomicReference<String> traceIdInListener = new AtomicReference<>();
        private final AtomicReference<String> eventIdInMdc = new AtomicReference<>();

        private Captured(String topic) {
            this.topic = topic;
        }
    }
}
