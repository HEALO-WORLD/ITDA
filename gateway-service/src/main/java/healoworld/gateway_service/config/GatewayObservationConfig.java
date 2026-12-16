package healoworld.gateway_service.config;

import healoworld.gateway_service.observation.QueryStrippingGatewayObservationConvention;
import org.springframework.cloud.gateway.filter.headers.observation.GatewayObservationConvention;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Gateway 분산 추적 계측 설정.
 *
 * <p>Spring Cloud Gateway의 {@code GatewayMetricsAutoConfiguration}은
 * {@code ObjectProvider<GatewayObservationConvention>}으로 사용자 Convention 빈을 찾아
 * {@code ObservedRequestHttpHeadersFilter}(하위 서비스 호출 CLIENT Observation 생성)에 전달한다.
 * 빈이 없으면 쿼리스트링까지 기록하는 기본 Convention을 쓰므로, 여기서 쿼리스트링을 제외하는 Convention을 등록한다.
 *
 * <p>ObservationFilter(전역 후처리) 대신 Convention을 쓴 이유:
 * Observation 생성 시점에 이 Observation 종류에만 적용되고, 키 이름 추측 없이 값을 만드는 곳 자체를 바꾸므로
 * 다른 서비스·다른 Observation의 속성에는 영향을 주지 않는다.
 */
@Configuration(proxyBeanMethods = false)
public class GatewayObservationConfig {

    @Bean
    public GatewayObservationConvention gatewayObservationConvention() {
        return new QueryStrippingGatewayObservationConvention();
    }
}
