package healoworld.gateway_service.observation;

import io.micrometer.common.KeyValue;
import io.micrometer.common.KeyValues;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.headers.observation.DefaultGatewayObservationConvention;
import org.springframework.cloud.gateway.filter.headers.observation.GatewayContext;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;

import java.net.URI;
import java.util.List;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 쿼리스트링 제외 Convention 단위 테스트.
 * 환자명·연락처는 모두 가상 값이며, URL 인코딩된 형태로 요청에 넣는다.
 */
class QueryStrippingGatewayObservationConventionTest {

    // "가상환자" UTF-8 URL 인코딩, 가상 연락처
    private static final String ENCODED_NAME = "%EA%B0%80%EC%83%81%ED%99%98%EC%9E%90";
    private static final String FAKE_PHONE = "010-0000-0000";
    private static final String URL_WITH_QUERY = "http://localhost:8080/api/v1/referrals?patientName=" + ENCODED_NAME
            + "&patientPhone=" + FAKE_PHONE + "&page=0#frag";

    private final QueryStrippingGatewayObservationConvention convention = new QueryStrippingGatewayObservationConvention();

    @Test
    @DisplayName("[원인 재현] 기본 Convention은 http.uri에 쿼리스트링(인코딩된 환자명)을 그대로 기록한다")
    void defaultConventionRecordsQueryString() {
        KeyValues values = DefaultGatewayObservationConvention.INSTANCE.getHighCardinalityKeyValues(context(URL_WITH_QUERY));

        assertThat(value(values, "http.uri")).contains("patientName=" + ENCODED_NAME);
    }

    @Test
    @DisplayName("http.uri에는 scheme, host, port, path만 남고 쿼리스트링·fragment는 제외된다")
    void stripsQueryString() {
        KeyValues values = convention.getHighCardinalityKeyValues(context(URL_WITH_QUERY));

        assertThat(keys(values, "http.uri")).hasSize(1);
        String uri = value(values, "http.uri");
        assertThat(uri).isEqualTo("http://localhost:8080/api/v1/referrals");
        assertThat(uri).doesNotContain("?", "#", "patientName", ENCODED_NAME, FAKE_PHONE, "page=");
    }

    @Test
    @DisplayName("쿼리스트링이 없는 요청은 기존 기록 값과 같다")
    void sameAsDefaultWithoutQuery() {
        GatewayContext ctx = context("http://localhost:8080/api/v1/referrals/123");

        assertThat(convention.getHighCardinalityKeyValues(ctx))
                .isEqualTo(DefaultGatewayObservationConvention.INSTANCE.getHighCardinalityKeyValues(ctx));
    }

    @Test
    @DisplayName("인코딩된 path는 디코딩하지 않고 원문 그대로 기록한다")
    void keepsRawPath() {
        assertThat(QueryStrippingGatewayObservationConvention.withoutQuery(URI.create("http://h:1/a%20b/c?x=1")))
                .isEqualTo("http://h:1/a%20b/c");
        assertThat(QueryStrippingGatewayObservationConvention.withoutQuery(URI.create("http://user:pw@h/a?x=1")))
                .as("userinfo도 기록하지 않는다").isEqualTo("http://h/a");
        assertThat(QueryStrippingGatewayObservationConvention.withoutQuery(URI.create("/a/b?x=1")))
                .as("상대 URI는 path만").isEqualTo("/a/b");
    }

    @Test
    @DisplayName("low-cardinality 키(메트릭 태그)와 Observation 이름은 기본 Convention과 동일하다")
    void lowCardinalityUnchanged() {
        GatewayContext ctx = context(URL_WITH_QUERY);

        assertThat(convention.getLowCardinalityKeyValues(ctx))
                .isEqualTo(DefaultGatewayObservationConvention.INSTANCE.getLowCardinalityKeyValues(ctx));
        assertThat(convention.getName()).isEqualTo("http.client.requests");
        assertThat(convention.getContextualName(ctx)).isEqualTo("HTTP GET");
    }

    @Test
    @DisplayName("Convention은 기록 값만 만들며 실제 요청 URI는 바꾸지 않는다")
    void doesNotChangeRequest() {
        GatewayContext ctx = context(URL_WITH_QUERY);

        convention.getHighCardinalityKeyValues(ctx);

        assertThat(ctx.getRequest().getURI().toString()).isEqualTo(URL_WITH_QUERY);
    }

    private static GatewayContext context(String url) {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                // get(String)은 URI 템플릿으로 해석해 %를 다시 인코딩하므로, 이미 인코딩된 URI 객체를 그대로 넘긴다.
                MockServerHttpRequest.method(HttpMethod.GET, URI.create(url)).build());
        Route route = Route.async().id("referral-service").uri(URI.create("lb://referral-service"))
                .predicate(e -> true).build();
        exchange.getAttributes().put(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR, route);
        exchange.getResponse().setStatusCode(HttpStatus.OK);
        return new GatewayContext(new HttpHeaders(), exchange.getRequest(), exchange);
    }

    private static List<KeyValue> keys(KeyValues values, String key) {
        return StreamSupport.stream(values.spliterator(), false).filter(kv -> kv.getKey().equals(key)).toList();
    }

    private static String value(KeyValues values, String key) {
        return keys(values, key).getFirst().getValue();
    }
}
