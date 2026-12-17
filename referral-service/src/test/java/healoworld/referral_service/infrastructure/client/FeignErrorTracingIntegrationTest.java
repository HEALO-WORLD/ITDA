package healoworld.referral_service.infrastructure.client;

import com.sun.net.httpserver.HttpServer;
import feign.FeignException;
import feign.RetryableException;
import healoworld.referral_service.global.dto.ApiResponse;
import healoworld.referral_service.infrastructure.client.institution.EquipmentOwnerResponse;
import healoworld.referral_service.infrastructure.client.institution.InstitutionClient;
import healoworld.referral_service.support.PostgresContainerSupport;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.EventData;
import io.opentelemetry.sdk.trace.data.SpanData;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.cloud.client.ServiceInstance;
import org.springframework.cloud.client.discovery.simple.InstanceProperties;
import org.springframework.cloud.client.discovery.simple.SimpleDiscoveryProperties;
import org.springframework.cloud.client.loadbalancer.CompletionContext;
import org.springframework.cloud.client.loadbalancer.LoadBalancerLifecycle;
import org.springframework.cloud.client.loadbalancer.Request;
import org.springframework.cloud.client.loadbalancer.RequestDataContext;
import org.springframework.cloud.client.loadbalancer.Response;
import org.springframework.cloud.client.loadbalancer.ResponseData;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

import java.io.IOException;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Feign 호출이 네트워크 오류로 끝나도 CLIENT span과 http.client.requests 지표가 남는지 확인한다 (feign-micrometer 13.13 회귀 테스트)
 * <p>
 * - 앱 전체 컨텍스트의 실제 InstitutionClient를 쓴다. Feign Capability·LoadBalancer(SimpleDiscoveryClient)·타임아웃(application.yml)·
 *   Boot tracing 자동 구성이 운영과 같다. span은 메모리 exporter로 받는다
 * - 상대 서버는 모두 127.0.0.1의 테스트 전용 서버다. HTTP 서버(상태 코드·지연 응답), 연결을 받자마자 RST로 끊는 서버,
 *   아무도 듣지 않는 포트(연결 거부)를 쓴다
 * - 호출마다 부모 Observation 아래에서 한 번 부르고, 그 traceId의 span만 본다
 * - Observation scope 확인: LoadBalancerLifecycle.onStart는 Feign Capability가 감싼 Client.execute 안에서 불린다.
 *   여기서 현재 Observation과 MDC spanId를 기록해 호출 동안 CLIENT Observation이 열려 있었는지 본다
 * - 연결 타임아웃(라우팅되지 않는 주소)은 환경에 따라 결과가 달라 이 테스트에 넣지 않는다 (docs/DISTRIBUTED_TRACING.md 참고)
 * - HTTP 4xx·5xx는 디코더에서 FeignException이 되므로 span 상태는 UNSET 그대로다 (13.13에서도 바뀌지 않은 동작을 고정한다)
 */
@SpringBootTest(properties = {
        "management.tracing.sampling.probability=1.0",
        // Boot는 이 값이 false면 OTLP뿐 아니라 W3C 전파기도 noop으로 바꾼다. traceparent 전달을 보려고 켠다
        "management.tracing.export.enabled=true",
        "management.tracing.export.otlp.enabled=false",
        // 테스트마다 인스턴스 목록을 바꾸므로 LoadBalancer 인스턴스 캐시를 끈다 (테스트 전용)
        "spring.cloud.loadbalancer.cache.enabled=false"
})
@ActiveProfiles("test")
@Import(FeignErrorTracingIntegrationTest.TestConfig.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class FeignErrorTracingIntegrationTest extends PostgresContainerSupport {

    private static final String SERVICE_ID = "institution-service";
    // referral-service application.yml spring.cloud.openfeign.client.config.default.readTimeout
    private static final long READ_TIMEOUT_MS = 2_000;
    private static final long SLOW_RESPONSE_MS = 3_500;
    private static final String FEIGN_OBSERVATION = "http.client.requests";
    private static final String PARENT_OBSERVATION = "feign.error.tracing.parent";
    private static final Duration WAIT = Duration.ofSeconds(10);
    private static final String OWNER_URI_TEMPLATE = "/api/v1/internal/equipments/{equipmentId}/owner";

    private static final AttributeKey<String> EXCEPTION_TYPE = AttributeKey.stringKey("exception.type");
    private static final AttributeKey<String> HTTP_STATUS_CODE = AttributeKey.stringKey("http.status_code");

    // 응답 상태는 equipmentId로 고른다
    private static final UUID OK = UUID.fromString("00000000-0000-0000-0000-000000000200");
    private static final UUID BAD_REQUEST = UUID.fromString("00000000-0000-0000-0000-000000000400");
    private static final UUID NOT_FOUND = UUID.fromString("00000000-0000-0000-0000-000000000404");
    private static final UUID SERVER_ERROR = UUID.fromString("00000000-0000-0000-0000-000000000500");
    private static final UUID UNAVAILABLE = UUID.fromString("00000000-0000-0000-0000-000000000503");
    private static final UUID SLOW = UUID.fromString("00000000-0000-0000-0000-0000000005a0");
    private static final UUID OWNER_INSTITUTION = UUID.fromString("00000000-0000-0000-0000-00000000a001");

    private static final List<String> RECEIVED_TRACEPARENTS = new CopyOnWriteArrayList<>();
    private static final AtomicInteger RESET_ACCEPTS = new AtomicInteger();
    private static final HttpServer HTTP;
    private static final ServerSocket RESET_SERVER;
    private static final int CLOSED_PORT;

    static {
        try {
            HTTP = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            HTTP.createContext("/api/v1/internal/equipments/", exchange -> {
                RECEIVED_TRACEPARENTS.add(String.valueOf(exchange.getRequestHeaders().getFirst("traceparent")));
                String path = exchange.getRequestURI().getPath();
                int status = path.contains(BAD_REQUEST.toString()) ? 400
                        : path.contains(NOT_FOUND.toString()) ? 404
                        : path.contains(SERVER_ERROR.toString()) ? 500
                        : path.contains(UNAVAILABLE.toString()) ? 503
                        : 200;
                if (path.contains(SLOW.toString())) {
                    sleep(SLOW_RESPONSE_MS);
                }
                byte[] body = (status == 200
                        ? "{\"success\":true,\"data\":{\"equipmentId\":\"" + OK + "\",\"institutionId\":\"" + OWNER_INSTITUTION + "\"}}"
                        : "{\"success\":false,\"message\":\"stub error\"}").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                try {
                    exchange.sendResponseHeaders(status, body.length);
                    try (OutputStream out = exchange.getResponseBody()) {
                        out.write(body);
                    }
                } catch (IOException ignored) {
                    // 지연 응답 중 클라이언트가 먼저 끊으면 쓰기가 실패한다
                }
            });
            HTTP.start();

            // 요청을 읽고 응답 없이 RST로 끊는다 → HttpURLConnection이 SocketException(Connection reset)
            RESET_SERVER = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
            Thread resetter = new Thread(() -> {
                while (!RESET_SERVER.isClosed()) {
                    try (Socket socket = RESET_SERVER.accept()) {
                        RESET_ACCEPTS.incrementAndGet();
                        socket.getInputStream().read(new byte[1]);
                        socket.setSoLinger(true, 0);
                    } catch (IOException ignored) {
                        // 서버 종료
                    }
                }
            }, "feign-error-tracing-reset-server");
            resetter.setDaemon(true);
            resetter.start();

            // 잠깐 열었다 닫은 포트: 듣는 쪽이 없어 연결이 거부된다
            try (ServerSocket probe = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
                CLOSED_PORT = probe.getLocalPort();
            }
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @AfterAll
    static void stopServers() throws IOException {
        HTTP.stop(0);
        RESET_SERVER.close();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TestConfig {
        // Boot의 OpenTelemetry 자동 구성이 SpanExporter 빈을 모아 BatchSpanProcessor에 연결한다
        @Bean
        InMemorySpanExporter inMemorySpanExporter() {
            return InMemorySpanExporter.create();
        }

        // LoadBalancerClientFactory는 부모 컨텍스트의 LoadBalancerLifecycle 빈도 찾는다
        @Bean
        ScopeProbe scopeProbe(ObservationRegistry observationRegistry) {
            return new ScopeProbe(observationRegistry);
        }
    }

    /** Client.execute 안(로드밸런서 선택 직전)의 현재 Observation과 MDC를 기록한다 */
    static class ScopeProbe implements LoadBalancerLifecycle<RequestDataContext, ResponseData, ServiceInstance> {
        private final ObservationRegistry registry;
        private volatile String observationName;
        private volatile String mdcSpanId;
        private final AtomicInteger starts = new AtomicInteger();

        ScopeProbe(ObservationRegistry registry) {
            this.registry = registry;
        }

        @Override
        public void onStart(Request<RequestDataContext> request) {
            Observation current = registry.getCurrentObservation();
            observationName = current == null ? null : current.getContext().getName();
            mdcSpanId = MDC.get("spanId");
            starts.incrementAndGet();
        }

        @Override
        public void onStartRequest(Request<RequestDataContext> request, Response<ServiceInstance> lbResponse) {
        }

        @Override
        public void onComplete(CompletionContext<ResponseData, ServiceInstance, RequestDataContext> completionContext) {
        }

        void reset() {
            observationName = null;
            mdcSpanId = null;
            starts.set(0);
        }
    }

    @Autowired private InstitutionClient institutionClient;
    @Autowired private InMemorySpanExporter spanExporter;
    @Autowired private SdkTracerProvider tracerProvider;
    @Autowired private ObservationRegistry observationRegistry;
    @Autowired private MeterRegistry meterRegistry;
    @Autowired private SimpleDiscoveryProperties discovery;
    @Autowired private ScopeProbe scopeProbe;

    // ---------- HTTP 응답: 기존 동작 유지 ----------

    @Test
    @DisplayName("200: CLIENT span 1개, traceparent 전달, 응답 본문과 지표 유지")
    void ok() {
        Call call = call(httpUri(), OK);

        assertThat(call.error).isNull();
        assertThat(call.response.getData()).isEqualTo(new EquipmentOwnerResponse(OK, OWNER_INSTITUTION));
        assertHttpResponseTraced(call, 200);
    }

    @Test
    @DisplayName("400·404·500·503 응답: 예외 타입과 span 상태(UNSET)·http.status_code가 기존과 같다")
    void httpErrorStatuses() {
        assertHttpError(call(httpUri(), BAD_REQUEST), 400, FeignException.BadRequest.class);
        assertHttpError(call(httpUri(), NOT_FOUND), 404, FeignException.NotFound.class);
        assertHttpError(call(httpUri(), SERVER_ERROR), 500, FeignException.InternalServerError.class);
        assertHttpError(call(httpUri(), UNAVAILABLE), 503, FeignException.ServiceUnavailable.class);
    }

    // ---------- 네트워크 오류: 13.13에서 고쳐진 부분 ----------

    @Test
    @DisplayName("연결 거부: CLIENT span이 ERROR·ConnectException으로 끝나고 지표가 1 늘어난다")
    void connectionRefused() {
        Call call = call("http://127.0.0.1:" + CLOSED_PORT, OK);

        assertNetworkError(call, ConnectException.class);
        // 연결 전에 실패했으므로 상대가 받은 요청이 없다
        assertThat(call.traceparents).isEmpty();
    }

    @Test
    @DisplayName("응답 타임아웃: readTimeout(2초)에 끊기고, 상대가 받은 traceparent가 ERROR CLIENT span을 가리킨다")
    void readTimeout() {
        Call call = call(httpUri(), SLOW);

        assertNetworkError(call, SocketTimeoutException.class);
        // 타임아웃 정책 유지: 설정한 readTimeout에 끊기고, 상대 응답(3.5초)을 기다리지 않는다
        assertThat(call.elapsedMs).isBetween(READ_TIMEOUT_MS, SLOW_RESPONSE_MS - 500);
        // 재시도 없음(Retryer.NEVER_RETRY): 상대는 요청을 한 번만 받는다.
        // 상대 쪽 SERVER span의 부모가 실제로 내보내진 CLIENT span이다 (13.6.1에서는 부모 없는 span이 됐다)
        assertThat(call.traceparents).containsExactly(traceparentOf(call.client()));
    }

    @Test
    @DisplayName("연결 리셋(IOException): CLIENT span이 ERROR·SocketException으로 끝나고 Feign은 다시 시도하지 않는다")
    void connectionReset() {
        Call call = call("http://127.0.0.1:" + RESET_SERVER.getLocalPort(), OK);

        assertNetworkError(call, SocketException.class);
        // Feign은 한 번만 시도한다 (CLIENT span·LoadBalancer 시작 1번은 assertCommonTracing에서 확인).
        // 상대가 받은 연결은 2개다: JDK HttpURLConnection(sun.net.www.http.HttpClient)이 응답 전에 끊긴 요청을
        // 내부에서 한 번 다시 보낸다 (POST도 sun.net.http.retryPost 기본값 true로 같다). Feign·Spring 설정이 아닌
        // JDK 기본 동작이며 Feign 버전과 관계없다. CLIENT span은 Feign 시도 단위라 1개다
        assertThat(call.resetAccepts).isEqualTo(2);
    }

    @Test
    @DisplayName("LoadBalancer 인스턴스 없음: 예외가 아닌 503 응답이라 span은 UNSET·503이고, 네트워크 오류(CLIENT_ERROR)와 구분된다")
    void loadBalancerNoInstance() {
        Call call = call(null, OK);

        assertThat(call.error).isInstanceOf(FeignException.ServiceUnavailable.class);
        assertThat(((FeignException) call.error).status()).isEqualTo(503);
        assertCommonTracing(call);
        SpanData client = call.client();
        assertThat(client.getStatus().getStatusCode()).isEqualTo(StatusCode.UNSET);
        assertThat(client.getAttributes().get(HTTP_STATUS_CODE)).isEqualTo("503");
        assertThat(exceptionEvents(client)).isEmpty();
        assertThat(call.metricTags()).containsEntry("http.status_code", "503").containsEntry("error", "none");
        // 상대 서버까지 가지 않았다 (실제 503 응답과의 차이)
        assertThat(call.traceparents).isEmpty();
    }

    @Test
    @DisplayName("네트워크 오류 다음 정상 요청: 이전 Trace·Observation·MDC가 남지 않는다")
    void normalCallAfterNetworkError() {
        Call failed = call("http://127.0.0.1:" + CLOSED_PORT, OK);
        assertNetworkError(failed, ConnectException.class);

        Call next = call(httpUri(), OK);

        assertThat(next.error).isNull();
        assertHttpResponseTraced(next, 200);
        assertThat(next.client().getTraceId()).isNotEqualTo(failed.client().getTraceId());
        assertThat(next.probeMdcSpanId).isNotEqualTo(failed.client().getSpanId());
    }

    // ---------- 검증 ----------

    private void assertHttpError(Call call, int status, Class<? extends FeignException> type) {
        assertThat(call.error).isInstanceOf(type);
        assertThat(((FeignException) call.error).status()).isEqualTo(status);
        assertHttpResponseTraced(call, status);
    }

    // 상대가 응답한 호출: span은 UNSET, http.status_code는 응답 코드, 예외 이벤트 없음
    private void assertHttpResponseTraced(Call call, int status) {
        assertCommonTracing(call);
        SpanData client = call.client();
        assertThat(client.getStatus().getStatusCode()).isEqualTo(StatusCode.UNSET);
        assertThat(client.getAttributes().get(HTTP_STATUS_CODE)).isEqualTo(String.valueOf(status));
        assertThat(exceptionEvents(client)).isEmpty();
        assertThat(call.traceparents).containsExactly(traceparentOf(client));
        assertThat(call.metricTags())
                .containsEntry("http.status_code", String.valueOf(status))
                .containsEntry("error", "none");
    }

    // 네트워크 오류: 기존 예외(RetryableException, status -1)는 그대로이고 CLIENT span·지표가 오류로 남는다
    private void assertNetworkError(Call call, Class<? extends IOException> cause) {
        assertThat(call.error).isInstanceOf(RetryableException.class);
        assertThat(((RetryableException) call.error).status()).isEqualTo(-1);
        assertThat(call.error.getCause()).isInstanceOf(cause);

        assertCommonTracing(call);
        SpanData client = call.client();
        assertThat(client.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
        assertThat(exceptionEvents(client))
                .singleElement()
                .satisfies(event -> assertThat(event.getAttributes().get(EXCEPTION_TYPE)).isEqualTo(cause.getName()));
        assertThat(client.getAttributes().get(HTTP_STATUS_CODE)).isEqualTo("CLIENT_ERROR");
        assertThat(call.metricTags())
                .containsEntry("http.status_code", "CLIENT_ERROR")
                .containsEntry("error", cause.getSimpleName());
    }

    // 모든 호출에 공통: 시도 1번 = CLIENT span 1개, 부모-자식 관계, 호출 동안 scope, 호출 뒤 컨텍스트 복원, 지표 1건
    private void assertCommonTracing(Call call) {
        assertThat(call.clientSpans).as("CLIENT span (호출 1번에 1개)").hasSize(1);
        SpanData client = call.client();
        assertThat(client.getTraceId()).isEqualTo(call.parent.getTraceId());
        assertThat(client.getParentSpanId()).isEqualTo(call.parent.getSpanId());
        assertThat(client.hasEnded()).isTrue();

        // 호출 동안 CLIENT Observation이 현재 Observation이고, 로그 MDC도 CLIENT span을 가리킨다
        assertThat(call.probeStarts).isEqualTo(1);
        assertThat(call.probeObservation).isEqualTo(FEIGN_OBSERVATION);
        assertThat(call.probeMdcSpanId).isEqualTo(client.getSpanId());

        // 호출이 끝나면 부모 span으로 돌아오고, 부모를 닫으면 아무것도 남지 않는다
        assertThat(call.mdcInParent).isEqualTo(call.parent.getSpanId());
        assertThat(call.mdcAfterCall).isEqualTo(call.mdcInParent);
        assertThat(call.currentAfterCall).isEqualTo(PARENT_OBSERVATION);
        assertThat(call.mdcAfterParent).isNull();
        assertThat(call.currentAfterParent).isNull();

        // http.client.requests: 이 호출로 늘어난 시계열은 하나이고 1만 늘었다 (중복 기록 없음)
        assertThat(call.metricDelta).as("http.client.requests 증가분").hasSize(1);
        assertThat(call.metricDelta.values()).containsExactly(1L);
        // URI 태그는 경로 템플릿이라 장비 ID가 지표에 들어가지 않는다 (오류 시계열도 같다)
        assertThat(call.metricTags()).containsEntry("http.url", OWNER_URI_TEMPLATE);
    }

    // ---------- 호출 ----------

    private Call call(String uri, UUID equipmentId) {
        target(uri);
        spanExporter.reset();
        RECEIVED_TRACEPARENTS.clear();
        RESET_ACCEPTS.set(0);
        scopeProbe.reset();
        // 이전 호출의 컨텍스트가 남아 있지 않은 상태에서 시작한다
        assertThat(observationRegistry.getCurrentObservation()).isNull();
        assertThat(MDC.get("spanId")).isNull();

        Map<Meter.Id, Long> before = feignTimerCounts();
        Call call = new Call();
        Observation parent = Observation.createNotStarted(PARENT_OBSERVATION, observationRegistry).start();
        long start = System.nanoTime();
        try (Observation.Scope ignored = parent.openScope()) {
            call.mdcInParent = MDC.get("spanId");
            try {
                call.response = institutionClient.getEquipmentOwner(equipmentId);
            } catch (Exception e) {
                call.error = e;
            }
            call.elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            call.mdcAfterCall = MDC.get("spanId");
            Observation current = observationRegistry.getCurrentObservation();
            call.currentAfterCall = current == null ? null : current.getContext().getName();
        } finally {
            parent.stop();
        }
        call.mdcAfterParent = MDC.get("spanId");
        call.currentAfterParent = observationRegistry.getCurrentObservation();

        call.probeObservation = scopeProbe.observationName;
        call.probeMdcSpanId = scopeProbe.mdcSpanId;
        call.probeStarts = scopeProbe.starts.get();
        call.traceparents = List.copyOf(RECEIVED_TRACEPARENTS);
        call.resetAccepts = RESET_ACCEPTS.get();
        call.metricDelta = delta(before, feignTimerCounts());

        // 부모 span이 내보내졌으면 그보다 먼저 끝난 CLIENT span도 내보내졌다
        tracerProvider.forceFlush().join(WAIT.toSeconds(), TimeUnit.SECONDS);
        call.parent = await().atMost(WAIT).until(
                () -> spanExporter.getFinishedSpanItems().stream()
                        .filter(span -> span.getName().equals(PARENT_OBSERVATION))
                        .findFirst().orElse(null),
                span -> span != null);
        call.clientSpans = spanExporter.getFinishedSpanItems().stream()
                .filter(span -> span.getTraceId().equals(call.parent.getTraceId()))
                .filter(span -> span.getKind() == SpanKind.CLIENT)
                .toList();
        return call;
    }

    private void target(String uri) {
        discovery.getInstances().clear();
        if (uri != null) {
            InstanceProperties instance = new InstanceProperties();
            instance.setInstanceId(SERVICE_ID + "-test");
            instance.setServiceId(SERVICE_ID);
            instance.setUri(URI.create(uri));
            discovery.getInstances().put(SERVICE_ID, new ArrayList<>(List.of(instance)));
        }
    }

    // InstitutionClient의 http.client.requests 시계열별 누적 건수 (clientName 태그는 Feign 인터페이스의 FQCN)
    private Map<Meter.Id, Long> feignTimerCounts() {
        Map<Meter.Id, Long> counts = new HashMap<>();
        for (Timer timer : meterRegistry.find(FEIGN_OBSERVATION).tag("clientName", InstitutionClient.class.getName()).timers()) {
            counts.put(timer.getId(), timer.count());
        }
        return counts;
    }

    private static Map<Meter.Id, Long> delta(Map<Meter.Id, Long> before, Map<Meter.Id, Long> after) {
        Map<Meter.Id, Long> delta = new HashMap<>();
        after.forEach((id, count) -> {
            long diff = count - before.getOrDefault(id, 0L);
            if (diff != 0) {
                delta.put(id, diff);
            }
        });
        return delta;
    }

    private String httpUri() {
        return "http://127.0.0.1:" + HTTP.getAddress().getPort();
    }

    private static String traceparentOf(SpanData span) {
        // 플래그는 span 컨텍스트 값을 쓴다 (샘플링 01에 W3C random trace-id 플래그 02가 더해져 03이 된다)
        return "00-" + span.getTraceId() + "-" + span.getSpanId() + "-" + span.getSpanContext().getTraceFlags().asHex();
    }

    private static List<EventData> exceptionEvents(SpanData span) {
        return span.getEvents().stream().filter(event -> event.getName().equals("exception")).toList();
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static final class Call {
        ApiResponse<EquipmentOwnerResponse> response;
        Exception error;
        long elapsedMs;
        String mdcInParent;
        String mdcAfterCall;
        String currentAfterCall;
        String mdcAfterParent;
        Observation currentAfterParent;
        String probeObservation;
        String probeMdcSpanId;
        int probeStarts;
        List<String> traceparents;
        int resetAccepts;
        Map<Meter.Id, Long> metricDelta;
        SpanData parent;
        List<SpanData> clientSpans;

        SpanData client() {
            assertThat(clientSpans).as("CLIENT span (호출 1번에 1개)").hasSize(1);
            return clientSpans.getFirst();
        }

        Map<String, String> metricTags() {
            assertThat(metricDelta).as("http.client.requests 증가분").hasSize(1);
            Map<String, String> tags = new HashMap<>();
            metricDelta.keySet().iterator().next().getTags().forEach(tag -> tags.put(tag.getKey(), tag.getValue()));
            return tags;
        }
    }
}
