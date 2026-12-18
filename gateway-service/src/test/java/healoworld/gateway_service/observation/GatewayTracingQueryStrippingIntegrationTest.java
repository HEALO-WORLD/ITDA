package healoworld.gateway_service.observation;

import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 실제 Gateway 라우팅 경로(Netty 서버 → 필터 체인 → NettyRoutingFilter → 하위 서비스)를 거쳐
 * 쿼리스트링 제외가 적용되는지 검증한다.
 *
 * <ul>
 *   <li>하위 서비스는 JDK 내장 HttpServer로 대신한다. 받은 쿼리스트링과 traceparent를 기록한다.</li>
 *   <li>span은 테스트용 SpanExporter 빈으로 수집한다. Boot는 모든 SpanExporter 빈을 BatchSpanProcessor에 연결하므로
 *       OTLP 전송(TRACING_EXPORT_ENABLED)이 꺼진 테스트에서도 실제 export 직전 데이터를 확인할 수 있다.</li>
 *   <li>환자명·연락처는 가상 값이다.</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class GatewayTracingQueryStrippingIntegrationTest {

    private static final String ROUTE_ID = "tracing-test-backend";
    // JWT 필터의 공개 경로를 사용해 인증 없이 라우팅되게 한다.
    private static final String PATH = "/api/v1/institutions/public";
    private static final String ENCODED_NAME = "%EA%B0%80%EC%83%81%ED%99%98%EC%9E%90"; // "가상환자"
    private static final String FAKE_PHONE = "010-0000-0000";
    private static final String RAW_QUERY = "patientName=" + ENCODED_NAME + "&patientPhone=" + FAKE_PHONE + "&page=0";

    private static final HttpServer BACKEND;
    private static final Map<String, String> RECEIVED = new ConcurrentHashMap<>();

    static {
        try {
            BACKEND = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        BACKEND.createContext("/", exchange -> {
            String rawQuery = exchange.getRequestURI().getRawQuery();
            RECEIVED.put("query", rawQuery == null ? "" : rawQuery);
            String traceparent = exchange.getRequestHeaders().getFirst("traceparent");
            RECEIVED.put("traceparent", traceparent == null ? "" : traceparent);
            byte[] body = "[]".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        BACKEND.start();
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        // 이 테스트에서는 Eureka(lb://) 대신 로컬 스텁으로 가는 단일 라우트만 둔다.
        registry.add("spring.cloud.gateway.server.webflux.routes[0].id", () -> ROUTE_ID);
        registry.add("spring.cloud.gateway.server.webflux.routes[0].uri",
                () -> "http://127.0.0.1:" + BACKEND.getAddress().getPort());
        registry.add("spring.cloud.gateway.server.webflux.routes[0].predicates[0]", () -> "Path=" + PATH);
        registry.add("management.server.port", () -> "0");
        registry.add("management.tracing.sampling.probability", () -> "1.0");
    }

    @AfterAll
    static void stopBackend() {
        BACKEND.stop(0);
    }

    @TestConfiguration
    static class CapturingExporterConfig {
        @Bean
        CapturingSpanExporter capturingSpanExporter() {
            return new CapturingSpanExporter();
        }
    }

    @LocalServerPort
    int port;

    @LocalManagementPort
    int managementPort;

    @Autowired
    CapturingSpanExporter exporter;

    @Autowired
    SdkTracerProvider tracerProvider;

    @Autowired
    MeterRegistry meterRegistry;

    @BeforeEach
    void reset() {
        tracerProvider.forceFlush().join(5, TimeUnit.SECONDS);
        exporter.spans.clear();
        RECEIVED.clear();
    }

    @Test
    @DisplayName("쿼리스트링은 하위 서비스에 그대로 전달되고, export되는 span에는 남지 않는다")
    void queryStringIsForwardedButNotRecorded() throws Exception {
        String traceId = "4bf92f3577b34da6a3ce929d0e0e4736";
        String parentSpanId = "00f067aa0ba902b7";

        HttpResponse<String> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + PATH + "?" + RAW_QUERY))
                        .header("traceparent", "00-" + traceId + "-" + parentSpanId + "-01")
                        .GET().build(),
                HttpResponse.BodyHandlers.ofString());
        // SERVER span은 응답 전송이 끝난 뒤 닫히므로, 클라이언트가 응답을 받은 직후에는 아직 없을 수 있다. 최대 5초 기다린다.
        List<SpanData> spans = awaitSpans(traceId, 2);

        // 1) 실제 요청은 변경되지 않는다: API 검색 조건이 하위 서비스에 그대로 도착
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(RECEIVED.get("query")).isEqualTo(RAW_QUERY);

        // 2) export된 모든 gateway span의 모든 속성 값에 쿼리스트링·민감 값이 없다
        assertThat(spans).hasSize(2);
        for (SpanData span : spans) {
            span.getAttributes().forEach((key, value) -> assertThat(String.valueOf(value))
                    .as("span %s 속성 %s", span.getName(), key.getKey())
                    .doesNotContain("?", "patientName", "patientPhone", ENCODED_NAME, FAKE_PHONE, "가상환자"));
            assertThat(span.getName()).doesNotContain("?", "patientName");
            assertThat(span.getEvents()).isEmpty();
        }

        SpanData server = spans.stream().filter(s -> s.getKind() == SpanKind.SERVER).findFirst().orElseThrow();
        SpanData client = spans.stream().filter(s -> s.getKind() == SpanKind.CLIENT).findFirst().orElseThrow();

        // 3) CLIENT span의 http.uri는 path까지만 기록되고, 상태 코드·라우트 정보는 유지된다
        assertThat(client.getAttributes().get(AttributeKey.stringKey("http.uri")))
                .isEqualTo("http://localhost:" + port + PATH);
        assertThat(client.getAttributes().get(AttributeKey.stringKey("http.status_code"))).isEqualTo("200");
        assertThat(client.getAttributes().get(AttributeKey.stringKey("spring.cloud.gateway.route.id"))).isEqualTo(ROUTE_ID);
        assertThat(server.getAttributes().get(AttributeKey.stringKey("http.url"))).isEqualTo(PATH);

        // 4) Trace ID와 부모·자식 관계 유지: 외부 traceparent → SERVER → CLIENT → 하위 서비스 traceparent
        assertThat(server.getParentSpanId()).isEqualTo(parentSpanId);
        assertThat(client.getParentSpanId()).isEqualTo(server.getSpanId());
        assertThat(RECEIVED.get("traceparent")).isEqualTo("00-" + traceId + "-" + client.getSpanId() + "-01");

        // 5) 메트릭은 유지된다: 같은 Observation이 만든 Timer에 route·status 태그가 있고 http.uri 태그는 없다
        Timer clientTimer = meterRegistry.find("http.client.requests").tag("spring.cloud.gateway.route.id", ROUTE_ID)
                .tag("http.status_code", "200").timer();
        assertThat(clientTimer).isNotNull();
        assertThat(clientTimer.count()).isGreaterThanOrEqualTo(1);
        assertThat(clientTimer.getId().getTag("http.uri")).isNull();
        assertThat(meterRegistry.find("http.server.requests").tag("status", "200").timer()).isNotNull();
    }

    @Test
    @DisplayName("actuator 요청은 trace로 export되지 않지만 메트릭은 그대로 기록된다")
    void actuatorRequestsAreNotExported() throws Exception {
        HttpClient http = HttpClient.newHttpClient();
        // /actuator/prometheus는 @SpringBootTest가 메트릭 export(Prometheus 레지스트리)를 기본으로 끄므로 404다.
        // 같은 규칙(uri가 /actuator로 시작)이므로 여기서는 health로 검증하고, prometheus는 실제 Docker 환경에서 확인한다.
        for (String path : List.of("/actuator/health")) {
            HttpResponse<String> response = http.send(
                    HttpRequest.newBuilder(URI.create("http://localhost:" + managementPort + path)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).as(path).isEqualTo(200);
        }
        // 서버 span 종료(응답 전송 후)를 기다린 뒤 확인한다. 제외 규칙이 없다면 이 사이에 export된다.
        Thread.sleep(500);
        tracerProvider.forceFlush().join(5, TimeUnit.SECONDS);

        // span은 만들어졌지만(SpanExportingPredicate가 export 직전에 거름) Collector로 갈 목록에는 없다
        assertThat(exporter.spans).noneMatch(s -> String.valueOf(
                s.getAttributes().get(AttributeKey.stringKey("http.url"))).startsWith("/actuator"));
        // 같은 Observation이 만든 메트릭은 유지된다(Grafana 경보·대시보드의 http_server_requests 분모 유지)
        assertThat(meterRegistry.find("http.server.requests").tag("uri", "/actuator/health").timer()).isNotNull();
    }

    private List<SpanData> awaitSpans(String traceId, int expected) throws InterruptedException {
        List<SpanData> spans = List.of();
        for (int i = 0; i < 50 && spans.size() < expected; i++) {
            tracerProvider.forceFlush().join(5, TimeUnit.SECONDS);
            spans = exporter.spans.stream().filter(s -> s.getTraceId().equals(traceId)).toList();
            if (spans.size() < expected) {
                Thread.sleep(100);
            }
        }
        return spans;
    }

    /** export 직전 span을 메모리에 모은다(테스트 전용). */
    static class CapturingSpanExporter implements SpanExporter {
        final List<SpanData> spans = new CopyOnWriteArrayList<>();

        @Override
        public CompletableResultCode export(Collection<SpanData> batch) {
            spans.addAll(batch);
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode flush() {
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode shutdown() {
            return CompletableResultCode.ofSuccess();
        }
    }
}
