package healoworld.referral_service.application.service;

import healoworld.referral_service.domain.entity.EquipmentIncident;
import healoworld.referral_service.domain.entity.IncidentReferral;
import healoworld.referral_service.global.config.QuerydslConfig;
import healoworld.referral_service.global.tracing.TraceParent;
import healoworld.referral_service.infrastructure.repository.EquipmentIncidentLockRepository;
import healoworld.referral_service.infrastructure.repository.EquipmentIncidentRepository;
import healoworld.referral_service.infrastructure.repository.IncidentReferralRepository;
import healoworld.referral_service.infrastructure.repository.IncidentTaskTraceParent;
import healoworld.referral_service.support.PostgresContainerSupport;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.otel.bridge.OtelCurrentTraceContext;
import io.micrometer.tracing.otel.bridge.OtelPropagator;
import io.micrometer.tracing.otel.bridge.OtelTracer;
import io.micrometer.tracing.propagation.Propagator;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 장애 저장 시점 trace context(p_equipment_incidents.trace_parent) 기록과 작업별 일괄 조회를 실제 INSERT로 확인한다 (테스트 전용 PostgreSQL)
 * <p>
 * - Hibernate가 Spring 빈 컨테이너로 만든 EquipmentIncidentTraceListener가 @PrePersist에서 실제로 호출되는지 본다
 * - Tracer·Propagator는 운영과 같은 OpenTelemetry 구현(OtelTracer 브리지 + W3C 전파)이다
 * - 가상 데이터만 쓴다. 테스트가 만든 행만 끝날 때 지운다
 */
@DataJpaTest
@Import({EquipmentIncidentService.class, EquipmentIncidentLockRepository.class, QuerydslConfig.class,
        EquipmentIncidentTraceParentIntegrationTest.TracingConfig.class})
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class EquipmentIncidentTraceParentIntegrationTest extends PostgresContainerSupport {

    private static final LocalDateTime AT = LocalDateTime.of(2026, 11, 2, 9, 0);

    @TestConfiguration(proxyBeanMethods = false)
    static class TracingConfig {
        @Bean(destroyMethod = "close")
        SdkTracerProvider sdkTracerProvider() {
            return SdkTracerProvider.builder().build();
        }

        @Bean
        Tracer tracer(SdkTracerProvider provider) {
            return new OtelTracer(provider.get("test"), new OtelCurrentTraceContext(), event -> { });
        }

        @Bean
        Propagator propagator(SdkTracerProvider provider) {
            return new OtelPropagator(ContextPropagators.create(W3CTraceContextPropagator.getInstance()), provider.get("test"));
        }
    }

    @Autowired private EquipmentIncidentService equipmentIncidentService;
    @Autowired private EquipmentIncidentRepository equipmentIncidentRepository;
    @Autowired private IncidentReferralRepository incidentReferralRepository;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private Tracer tracer;

    private final Set<UUID> incidentIds = new HashSet<>();

    @AfterEach
    void cleanUp() {
        for (UUID incidentId : incidentIds) {
            jdbcTemplate.update("delete from p_incident_referrals where incident_id = ?", incidentId);
            jdbcTemplate.update("delete from p_equipment_incidents where id = ?", incidentId);
        }
    }

    private record Event(UUID sourceEventId, UUID equipmentId, UUID institutionId) {
        static Event random() {
            return new Event(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        }
    }

    private UUID register(Event event) {
        UUID id = equipmentIncidentService.register(event.sourceEventId, event.equipmentId, event.institutionId,
                "가상 장애 사유", AT, AT, AT.plusHours(2));
        incidentIds.add(id);
        return id;
    }

    private UUID registerInSpan(Event event, Span span) {
        try (Tracer.SpanInScope ignored = tracer.withSpan(span)) {
            return register(event);
        }
    }

    private String storedTraceParent(UUID incidentId) {
        return jdbcTemplate.queryForObject("select trace_parent from p_equipment_incidents where id = ?", String.class, incidentId);
    }

    private static String prefixOf(Span span) {
        return "00-" + span.context().traceId() + "-" + span.context().spanId() + "-";
    }

    @Test
    @DisplayName("소비 span 안에서 등록하면 그 span의 traceparent가 실제 INSERT에 기록된다")
    void recordsConsumerSpanOnInsert() {
        Span consumer = tracer.nextSpan().name("equipment-events process").start();
        UUID id;
        try {
            id = registerInSpan(Event.random(), consumer);
        } finally {
            consumer.end();
        }

        assertThat(storedTraceParent(id)).hasSize(TraceParent.LENGTH).startsWith(prefixOf(consumer));
        assertThat(equipmentIncidentRepository.findById(id).orElseThrow().getTraceParent()).isEqualTo(storedTraceParent(id));
    }

    @Test
    @DisplayName("진행 중인 span 없이 등록하면 NULL이고 장애 등록은 그대로 성공한다")
    void nullWithoutSpan() {
        UUID id = register(Event.random());

        assertThat(storedTraceParent(id)).isNull();
        assertThat(equipmentIncidentRepository.findById(id)).isPresent();
    }

    @Test
    @DisplayName("같은 이벤트가 다른 span(재전달·중복)으로 다시 와도 처음 저장한 context와 updated_at을 바꾸지 않는다")
    void duplicateDoesNotOverwrite() {
        Event event = Event.random();
        Span first = tracer.nextSpan().name("equipment-events process").start();
        Span redelivered = tracer.nextSpan().name("equipment-events process").start();
        UUID id;
        UUID again;
        try {
            id = registerInSpan(event, first);
            String stored = storedTraceParent(id);
            LocalDateTime updatedAt = equipmentIncidentRepository.findById(id).orElseThrow().getUpdatedAt();

            again = registerInSpan(event, redelivered);

            assertThat(again).isEqualTo(id);
            assertThat(storedTraceParent(id)).isEqualTo(stored).startsWith(prefixOf(first));
            assertThat(equipmentIncidentRepository.findById(id).orElseThrow().getUpdatedAt()).isEqualTo(updatedAt);
        } finally {
            first.end();
            redelivered.end();
        }
    }

    @Test
    @DisplayName("처음에 span 없이 저장된 장애(NULL)는 나중 중복 이벤트가 span을 가져와도 NULL로 남는다")
    void nullStaysNullOnDuplicate() {
        Event event = Event.random();
        UUID id = register(event);
        Span later = tracer.nextSpan().name("equipment-events process").start();
        try {
            registerInSpan(event, later);
        } finally {
            later.end();
        }

        assertThat(storedTraceParent(id)).isNull();
    }

    @RepeatedTest(5)
    @DisplayName("같은 이벤트를 두 소비자가 동시에 등록해도 장애는 1건이고, 저장된 context는 두 span 중 하나(이긴 INSERT)다")
    void concurrentRegistration() throws Exception {
        Event event = Event.random();
        Span a = tracer.nextSpan().name("equipment-events process").start();
        Span b = tracer.nextSpan().name("equipment-events process").start();
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(1);
        try {
            List<Future<UUID>> results = new ArrayList<>();
            for (Span span : List.of(a, b)) {
                results.add(executor.submit(() -> {
                    ready.await();
                    return registerInSpan(event, span);
                }));
            }
            ready.countDown();
            UUID first = results.get(0).get(20, TimeUnit.SECONDS);
            UUID second = results.get(1).get(20, TimeUnit.SECONDS);

            assertThat(first).isEqualTo(second);
            assertThat(jdbcTemplate.queryForObject("select count(*) from p_equipment_incidents where source_event_id = ?",
                    Long.class, event.sourceEventId)).isEqualTo(1);
            String stored = storedTraceParent(first);
            assertThat(stored).satisfiesAnyOf(
                    value -> assertThat(value).startsWith(prefixOf(a)),
                    value -> assertThat(value).startsWith(prefixOf(b)));
        } finally {
            executor.shutdownNow();
            a.end();
            b.end();
        }
    }

    @Test
    @DisplayName("작업별 일괄 조회: 서로 다른 장애의 작업은 각자 장애 context를, NULL 장애(기존 행)의 작업은 결과에서 빠진다")
    void batchLookup() {
        Span spanA = tracer.nextSpan().name("equipment-events process").start();
        Span spanB = tracer.nextSpan().name("equipment-events process").start();
        UUID incidentA;
        UUID incidentB;
        try {
            incidentA = registerInSpan(Event.random(), spanA);
            incidentB = registerInSpan(Event.random(), spanB);
        } finally {
            spanA.end();
            spanB.end();
        }
        UUID legacyIncident = legacyIncidentWithoutTraceParent();
        UUID taskA1 = task(incidentA);
        UUID taskA2 = task(incidentA);
        UUID taskB = task(incidentB);
        UUID legacyTask = task(legacyIncident);

        Map<UUID, String> found = incidentReferralRepository
                .findIncidentTraceParents(List.of(taskA1, taskA2, taskB, legacyTask, UUID.randomUUID())).stream()
                .collect(Collectors.toMap(IncidentTaskTraceParent::getTaskId, IncidentTaskTraceParent::getTraceParent));

        assertThat(found).containsOnlyKeys(taskA1, taskA2, taskB);
        assertThat(found.get(taskA1)).isEqualTo(storedTraceParent(incidentA)).startsWith(prefixOf(spanA));
        assertThat(found.get(taskA2)).isEqualTo(found.get(taskA1));
        assertThat(found.get(taskB)).isEqualTo(storedTraceParent(incidentB)).startsWith(prefixOf(spanB));
    }

    // 이전 버전 앱이 저장한 장애: INSERT 컬럼 목록에 trace_parent가 없다
    private UUID legacyIncidentWithoutTraceParent() {
        UUID id = UUID.randomUUID();
        jdbcTemplate.update("""
                insert into p_equipment_incidents (id, source_event_id, equipment_id, institution_id, reason, status,
                  occurred_at, start_at, end_at, retry_count, created_at, updated_at)
                values (?, ?, ?, ?, '가상 장애 사유', 'OCCURRED', ?, ?, ?, 0, now(), now())
                """, id, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), AT, AT, AT.plusHours(2));
        incidentIds.add(id);
        assertThat(storedTraceParent(id)).isNull();
        return id;
    }

    private UUID task(UUID incidentId) {
        EquipmentIncident incident = equipmentIncidentRepository.getReferenceById(incidentId);
        return incidentReferralRepository.saveAndFlush(
                IncidentReferral.pending(incident, UUID.randomUUID(), UUID.randomUUID())).getId();
    }
}
