package healoworld.referral_service.infrastructure.client;

import feign.Capability;
import feign.FeignException;
import feign.InvocationHandlerFactory;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.springframework.stereotype.Component;

import java.time.Duration;

@Component
public class ReferralCircuitBreaker implements Capability {
    private final CircuitBreakerRegistry registry = CircuitBreakerRegistry.of(
            CircuitBreakerConfig.custom()
                    .slidingWindowSize(20)
                    .minimumNumberOfCalls(10)
                    .failureRateThreshold(50)
                    .waitDurationInOpenState(Duration.ofSeconds(10))
                    .permittedNumberOfCallsInHalfOpenState(3)
                    .ignoreException(error -> error instanceof FeignException e
                            && e.status() >= 400 && e.status() < 500)
                    .build());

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
