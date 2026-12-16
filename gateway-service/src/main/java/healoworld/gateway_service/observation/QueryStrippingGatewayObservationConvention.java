package healoworld.gateway_service.observation;

import io.micrometer.common.KeyValue;
import io.micrometer.common.KeyValues;
import org.springframework.cloud.gateway.filter.headers.observation.DefaultGatewayObservationConvention;
import org.springframework.cloud.gateway.filter.headers.observation.GatewayContext;
import org.springframework.http.server.reactive.ServerHttpRequest;

import java.net.URI;

/**
 * Gateway가 하위 서비스로 요청을 전달할 때 만드는 CLIENT Observation(span 이름 "HTTP GET" 등)의
 * {@code http.uri} 속성에서 쿼리스트링을 제외하는 Convention.
 *
 * <p>왜 필요한가: Spring Cloud Gateway 5.0.x의 {@link DefaultGatewayObservationConvention}은
 * {@code http.uri}에 {@code request.getURI().toString()}, 즉 쿼리스트링을 포함한 전체 URL을 기록한다.
 * IT:DA의 검색 API는 {@code ?patientName=...}처럼 환자 정보를 쿼리 파라미터로 받으므로,
 * 그대로 두면 환자명이 span 속성으로 Collector와 Tempo에 저장된다.
 *
 * <p>설계:
 * <ul>
 *   <li>특정 파라미터만 마스킹하지 않고 쿼리스트링 전체를 제외한다. 앞으로 새 검색 조건(연락처, 생년월일 등)이
 *       추가돼도 별도 등록 없이 보호되도록 하기 위해서다(허용 목록이 아닌 "기록하지 않음"이 기본값).</li>
 *   <li>사용자 정보(userinfo)와 fragment도 함께 제외하고 scheme, host, port, path만 남긴다.</li>
 *   <li>Observation에 기록되는 값만 바꾼다. 실제로 하위 서비스로 전달되는 요청 URL과 쿼리 파라미터는
 *       {@link GatewayContext}의 원본 요청을 그대로 사용하므로 변하지 않는다.</li>
 *   <li>span이 만들어지는 JVM 안에서 값이 정해지므로 민감 정보가 Collector로 전송되기 전에 제거된다.</li>
 *   <li>{@code http.uri}는 high-cardinality 키라 Prometheus 메트릭 태그에 쓰이지 않는다. low-cardinality 키
 *       (route id, method, status 등)는 부모 클래스 구현을 그대로 사용하므로 기존 메트릭은 바뀌지 않는다.</li>
 * </ul>
 */
public class QueryStrippingGatewayObservationConvention extends DefaultGatewayObservationConvention {

    /** Spring Cloud Gateway가 사용하는 키 이름. 원본 enum(GatewayDocumentedObservation)이 package-private이라 문자열로 둔다. */
    static final String HTTP_URI_KEY = "http.uri";

    @Override
    public KeyValues getHighCardinalityKeyValues(GatewayContext context) {
        KeyValues keyValues = super.getHighCardinalityKeyValues(context);
        ServerHttpRequest request = context.getRequest();
        if (request == null) {
            return keyValues;
        }
        // KeyValues는 키 기준으로 중복을 제거하며, 같은 키를 다시 and 하면 나중 값으로 대체된다.
        // 부모가 앞으로 다른 high-cardinality 키를 추가하더라도 유지되도록 대체 방식으로 구현한다.
        return keyValues.and(KeyValue.of(HTTP_URI_KEY, withoutQuery(request.getURI())));
    }

    /**
     * URI에서 scheme, host, port, path만 남긴다. 예:
     * {@code http://localhost:8080/api/v1/referrals?patientName=%EA%B0%80} → {@code http://localhost:8080/api/v1/referrals}
     *
     * <p>path는 인코딩된 원문({@code getRawPath})을 사용해 원래 요청의 표현을 바꾸지 않는다.
     */
    static String withoutQuery(URI uri) {
        String rawPath = uri.getRawPath() == null ? "" : uri.getRawPath();
        if (uri.getScheme() == null || uri.getHost() == null) {
            // 상대 URI이거나 host를 알 수 없으면 path만 기록한다.
            return rawPath;
        }
        StringBuilder sb = new StringBuilder()
                .append(uri.getScheme()).append("://").append(uri.getHost());
        if (uri.getPort() != -1) {
            sb.append(':').append(uri.getPort());
        }
        return sb.append(rawPath).toString();
    }
}
