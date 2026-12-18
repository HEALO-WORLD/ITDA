package healoworld.referral_service.infrastructure.client;

import feign.Feign;
import feign.FeignException;
import feign.Response;
import feign.Target;
import healoworld.referral_service.infrastructure.client.institution.InstitutionClient;
import healoworld.referral_service.infrastructure.client.slot.SlotClient;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.openfeign.support.SpringMvcContract;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ReferralCircuitBreakerTest {
    private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
    private final ReferralCircuitBreaker capability = new ReferralCircuitBreaker(
            new CircuitBreakerProperties(20, 10, 50, Duration.ofSeconds(10), 3),
            meterRegistry);
    private final AtomicInteger calls = new AtomicInteger();
    private final UUID id = UUID.randomUUID();

    private <T> T client(Class<T> type, String name, int status) {
        return Feign.builder()
                .contract(new SpringMvcContract())
                .addCapability(capability)
                .client((request, options) -> {
                    calls.incrementAndGet();
                    return Response.builder().request(request).status(status)
                            .headers(Map.of()).reason("test").build();
                })
                .target(new Target.HardCodedTarget<>(type, name, "http://" + name));
    }

    @Test
    void opensAcrossMethodsButOnlyForFailedService() {
        var institution = client(InstitutionClient.class, "institution-service", 500);
        var slot = client(SlotClient.class, "slot-service", 404);
        for (int i = 0; i < 10; i++) {
            assertThrows(FeignException.InternalServerError.class, () -> institution.check(id, id));
        }
        assertThrows(CallNotPermittedException.class, () -> institution.getEquipmentOwner(id));
        assertEquals(10, calls.get());
        assertThrows(FeignException.NotFound.class, () -> slot.getReservationContext(id));
        assertEquals(11, calls.get());

        assertEquals(1.0, meterRegistry.get("resilience4j.circuitbreaker.state")
                .tags("name", "institution-service", "state", "open").gauge().value());
        assertEquals(1.0, meterRegistry.get("resilience4j.circuitbreaker.not.permitted.calls")
                .tag("name", "institution-service").counter().count());
        assertEquals(1.0, meterRegistry.get("resilience4j.circuitbreaker.state")
                .tags("name", "slot-service", "state", "closed").gauge().value());
    }

    @Test
    void notFoundDoesNotOpenCircuit() {
        var slot = client(SlotClient.class, "slot-service", 404);
        for (int i = 0; i < 20; i++) {
            assertThrows(FeignException.NotFound.class, () -> slot.getReservationContext(id));
        }
        assertEquals(20, calls.get());
    }
}
