package healoworld.referral_service.infrastructure.client;

import feign.Capability;
import feign.FeignException;
import feign.InvocationHandlerFactory;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.micrometer.tagged.TaggedCircuitBreakerMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;

@Component
@EnableConfigurationProperties(CircuitBreakerProperties.class)
public class ReferralCircuitBreaker implements Capability {
    private final CircuitBreakerRegistry registry;

    public ReferralCircuitBreaker(CircuitBreakerProperties properties, MeterRegistry meterRegistry) {

        CircuitBreakerConfig config = CircuitBreakerConfig.custom()
                .slidingWindowSize(properties.slidingWindowSize())
                .minimumNumberOfCalls(properties.minimumNumberOfCalls())
                .failureRateThreshold(properties.failureRateThreshold())
                .waitDurationInOpenState(properties.waitDurationInOpenState())
                .permittedNumberOfCallsInHalfOpenState(properties.permittedNumberOfCallsInHalfOpenState())
                .ignoreException(error -> error instanceof FeignException e
                        && e.status() >= 400 && e.status() < 500)
                .build();

        this.registry = CircuitBreakerRegistry.of(config);

        TaggedCircuitBreakerMetrics
                .ofCircuitBreakerRegistry(registry)
                .bindTo(meterRegistry);
    }


    @Override
    public InvocationHandlerFactory enrich(InvocationHandlerFactory factory) {
        return (target, dispatch) -> {
            var handler = factory.create(target, dispatch);
            var breaker = registry.circuitBreaker(target.name());
            return (proxy, method, args) -> {
                if (method.getDeclaringClass() == Object.class) {
                    return handler.invoke(proxy, method, args);
                }
                return breaker.executeCheckedSupplier(() -> handler.invoke(proxy, method, args));
            };
        };
    }
}
