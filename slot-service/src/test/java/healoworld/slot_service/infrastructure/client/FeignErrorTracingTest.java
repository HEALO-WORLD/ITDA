package healoworld.slot_service.infrastructure.client;

import com.sun.net.httpserver.HttpServer;
import healoworld.slot_service.global.exception.BaseException;
import healoworld.slot_service.global.exception.ErrorCode;
import healoworld.slot_service.support.PostgresContainerSupport;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.cloud.client.discovery.simple.InstanceProperties;
import org.springframework.cloud.client.discovery.simple.SimpleDiscoveryProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.awaitility.Awaitility.await;

/**
 * slot-service의 실제 Feign 설정(institution-service 타임아웃·Capability·LoadBalancer)으로 네트워크 오류 때 CLIENT span이 남는지 확인한다
 * <p>
 * - 시나리오별 세부 검증(HTTP 4xx·5xx, 응답 타임아웃, 연결 리셋, scope, LoadBalancer 503)은
 *   referral-service FeignErrorTracingIntegrationTest가 맡고, 여기서는 정상 호출과 연결 거부만 본다
 * - 업무 계층(EquipmentOwnerClient)을 거쳐 불러 예외 변환(네트워크 오류 → REFERENCE_SERVICE_UNAVAILABLE)도 그대로인지 본다
 * - 상대 서버는 127.0.0.1의 테스트 전용 HTTP 서버와 아무도 듣지 않는 포트다
 */
@SpringBootTest(properties = {
        "management.tracing.sampling.probability=1.0",
        "management.tracing.export.enabled=true",
        "management.tracing.export.otlp.enabled=false",
        // 테스트마다 인스턴스 목록을 바꾸므로 LoadBalancer 인스턴스 캐시를 끈다 (테스트 전용)
        "spring.cloud.loadbalancer.cache.enabled=false"
})
@ActiveProfiles("test")
@Import(FeignErrorTracingTest.TestConfig.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class FeignErrorTracingTest extends PostgresContainerSupport {

    private static final String SERVICE_ID = "institution-service";
    private static final String PARENT_OBSERVATION = "feign.error.tracing.parent";
    private static final Duration WAIT = Duration.ofSeconds(10);
    private static final AttributeKey<String> EXCEPTION_TYPE = AttributeKey.stringKey("exception.type");
    private static final AttributeKey<String> HTTP_STATUS_CODE = AttributeKey.stringKey("http.status_code");

    private static final UUID EQUIPMENT_ID = UUID.fromString("00000000-0000-0000-0000-00000000e001");
    private static final UUID OWNER_INSTITUTION = UUID.fromString("00000000-0000-0000-0000-00000000a001");

    private static final HttpServer HTTP;
    private static final int CLOSED_PORT;

    static {
        try {
            HTTP = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            HTTP.createContext("/api/v1/internal/equipments/", exchange -> {
                byte[] body = ("{\"success\":true,\"data\":{\"equipmentId\":\"" + EQUIPMENT_ID
                        + "\",\"institutionId\":\"" + OWNER_INSTITUTION + "\"}}").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
            });
            HTTP.start();
            try (ServerSocket probe = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
                CLOSED_PORT = probe.getLocalPort();
            }
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @AfterAll
    static void stopServer() {
        HTTP.stop(0);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TestConfig {
        @Bean
        InMemorySpanExporter inMemorySpanExporter() {
            return InMemorySpanExporter.create();
        }
    }

    @Autowired private EquipmentOwnerClient equipmentOwnerClient;
    @Autowired private InMemorySpanExporter spanExporter;
    @Autowired private SdkTracerProvider tracerProvider;
    @Autowired private ObservationRegistry observationRegistry;
    @Autowired private MeterRegistry meterRegistry;
    @Autowired private SimpleDiscoveryProperties discovery;

    @Test
    @DisplayName("정상 호출: CLIENT span 1개(UNSET·200)와 지표 1건, 응답 값 유지")
    void normalCall() {
        target("http://127.0.0.1:" + HTTP.getAddress().getPort());
        double before = timerCount("none", "200");

        Traced<UUID> traced = traced(() -> equipmentOwnerClient.getOwnerInstitutionId(EQUIPMENT_ID));

        assertThat(traced.result).isEqualTo(OWNER_INSTITUTION);
        SpanData client = traced.singleClientSpan();
        assertThat(client.getStatus().getStatusCode()).isEqualTo(StatusCode.UNSET);
        assertThat(client.getAttributes().get(HTTP_STATUS_CODE)).isEqualTo("200");
        assertThat(timerCount("none", "200") - before).isEqualTo(1.0);
    }

    @Test
    @DisplayName("연결 거부: CLIENT span이 ERROR·ConnectException으로 끝나고 지표가 남으며, 업무 예외 변환은 그대로다")
    void connectionRefused() {
        target("http://127.0.0.1:" + CLOSED_PORT);
        double before = timerCount("ConnectException", "CLIENT_ERROR");

        Traced<BaseException> traced = traced(() -> catchThrowableOfType(BaseException.class,
                () -> equipmentOwnerClient.getOwnerInstitutionId(EQUIPMENT_ID)));

        assertThat(traced.result).isNotNull();
        assertThat(traced.result.getErrorCode()).isEqualTo(ErrorCode.REFERENCE_SERVICE_UNAVAILABLE);
        SpanData client = traced.singleClientSpan();
        assertThat(client.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
        assertThat(client.getEvents())
                .filteredOn(event -> event.getName().equals("exception"))
                .singleElement()
                .satisfies(event -> assertThat(event.getAttributes().get(EXCEPTION_TYPE))
                        .isEqualTo("java.net.ConnectException"));
        assertThat(client.getAttributes().get(HTTP_STATUS_CODE)).isEqualTo("CLIENT_ERROR");
        assertThat(timerCount("ConnectException", "CLIENT_ERROR") - before).isEqualTo(1.0);
    }

    // 부모 Observation 아래에서 한 번 부르고, 호출 뒤 MDC·현재 Observation이 복원됐는지 함께 본다
    private <T> Traced<T> traced(Supplier<T> body) {
        spanExporter.reset();
        Observation parent = Observation.createNotStarted(PARENT_OBSERVATION, observationRegistry).start();
        T result;
        try (Observation.Scope ignored = parent.openScope()) {
            String mdcBefore = MDC.get("spanId");
            result = body.get();
            assertThat(MDC.get("spanId")).isEqualTo(mdcBefore);
            assertThat(observationRegistry.getCurrentObservation()).isSameAs(parent);
        } finally {
            parent.stop();
        }
        assertThat(MDC.get("spanId")).isNull();
        assertThat(observationRegistry.getCurrentObservation()).isNull();

        tracerProvider.forceFlush().join(WAIT.toSeconds(), TimeUnit.SECONDS);
        SpanData parentSpan = await().atMost(WAIT).until(
                () -> spanExporter.getFinishedSpanItems().stream()
                        .filter(span -> span.getName().equals(PARENT_OBSERVATION))
                        .findFirst().orElse(null),
                span -> span != null);
        List<SpanData> clientSpans = spanExporter.getFinishedSpanItems().stream()
                .filter(span -> span.getTraceId().equals(parentSpan.getTraceId()))
                .filter(span -> span.getKind() == SpanKind.CLIENT)
                .toList();
        return new Traced<>(result, parentSpan, clientSpans);
    }

    private void target(String uri) {
        InstanceProperties instance = new InstanceProperties();
        instance.setInstanceId(SERVICE_ID + "-test");
        instance.setServiceId(SERVICE_ID);
        instance.setUri(URI.create(uri));
        discovery.getInstances().clear();
        discovery.getInstances().put(SERVICE_ID, new ArrayList<>(List.of(instance)));
    }

    // slot InstitutionClient의 http.client.requests 건수 (clientName 태그는 Feign 인터페이스의 FQCN)
    private double timerCount(String error, String statusCode) {
        return meterRegistry.find("http.client.requests")
                .tag("clientName", InstitutionClient.class.getName())
                .tag("error", error)
                .tag("http.status_code", statusCode)
                .timers().stream()
                .mapToDouble(Timer::count)
                .sum();
    }

    private record Traced<T>(T result, SpanData parent, List<SpanData> clientSpans) {
        SpanData singleClientSpan() {
            assertThat(clientSpans).as("CLIENT span (호출 1번에 1개)").hasSize(1);
            SpanData client = clientSpans.getFirst();
            assertThat(client.getParentSpanId()).isEqualTo(parent.getSpanId());
            assertThat(client.hasEnded()).isTrue();
            return client;
        }
    }
}
