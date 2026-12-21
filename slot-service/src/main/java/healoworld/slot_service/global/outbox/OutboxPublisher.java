package healoworld.slot_service.global.outbox;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "outbox.publish.enabled", havingValue = "true", matchIfMissing = true)
public class OutboxPublisher implements SmartLifecycle {

    private static final long SEND_TIMEOUT_SECONDS = 15;   // Kafka 응답 대기 시간
    static final int BATCH_SIZE = 100;   // 한 묶음에 읽는 최대 이벤트 수 (findTop100과 같게)

    // 한 회차에 보내는 최대 묶음 수
    // 스케줄러 스레드가 1개라 이벤트가 계속 쌓여도 다른 스케줄 작업(HOLD 만료 등)이 밀리지 않게 제한한다
    static final int MAX_BATCHES_PER_RUN = 10;

    // 종료 단계(phase)는 큰 값부터 멈춘다: Kafka 리스너(MAX-100) → 웹 서버(MAX-1024, MAX-2048)
    //   → 스케줄러(MAX/2) → [여기] → Eureka 등록 해제(0)
    // 이벤트를 저장하는 쪽이 모두 멈춘 뒤 producer가 닫히기 전에 남은 Outbox를 보낸다
    static final int SHUTDOWN_PHASE = Integer.MAX_VALUE / 2 - 1;
    private static final long NO_DEADLINE = Long.MAX_VALUE;

    private final OutboxEventRepository outboxEventRepository;
    private final KafkaTemplate<String, String> kafkaTemplate;
    private final Clock clock;
    private final Tracer tracer;
    private final Propagator propagator;
    private final OutboxPublishMetrics outboxPublishMetrics;

    // 스케줄 회차와 종료 직전 발행이 같은 이벤트를 동시에 읽어 두 번 보내지 않게 한다
    private final ReentrantLock publishLock = new ReentrantLock();
    private volatile boolean running;

    // 종료 직전 발행에 쓸 최대 시간. Docker는 SIGTERM 10초 뒤 강제 종료하므로 다른 종료 단계 시간을 남겨 둔다
    private Duration shutdownFlushTimeout = Duration.ofSeconds(3);

    @Value("${outbox.publish.shutdown-flush-timeout-ms:3000}")
    public void setShutdownFlushTimeoutMs(long millis) {
        this.shutdownFlushTimeout = Duration.ofMillis(millis);
    }

    @Scheduled(fixedDelayString = "${outbox.publish.fixed-delay-ms:1000}")   // 회차 종료 후 outbox.publish.fixed-delay-ms 뒤 시작
    public void publish() {
        publishLock.lock();
        try {
            for (int batch = 0; batch < MAX_BATCHES_PER_RUN; batch++) {
                if (publishBatch(NO_DEADLINE) < BATCH_SIZE) {
                    return;
                }
            }
        } finally {
            publishLock.unlock();
        }
    }

    @Override
    public void start() {
        running = true;
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return SHUTDOWN_PHASE;
    }

    // 종료 직전, 남은 Outbox를 제한 시간 안에서 비어질 때까지 보낸다
    // 제한 시간 안에 못 보낸 이벤트는 미발행으로 남아 다음 인스턴스가 발행한다 (유실 없음, 지연만 생김)
    @Override
    public void stop() {
        running = false;
        long startedAt = System.nanoTime();
        long deadline = startedAt + shutdownFlushTimeout.toNanos();
        int published = 0;
        try {
            if (!publishLock.tryLock(remainingNanos(deadline), TimeUnit.NANOSECONDS)) {
                log.warn("종료 전 Outbox 발행 건너뜀. 진행 중인 발행 회차가 제한 시간 안에 끝나지 않음. timeoutMs={}",
                        shutdownFlushTimeout.toMillis());
                return;
            }
            try {
                while (remainingNanos(deadline) > 0) {
                    int count = publishBatch(deadline);
                    published += count;
                    if (count < BATCH_SIZE) {
                        break;   // 다 보냈거나 실패. 실패한 이벤트는 다음 인스턴스가 보낸다
                    }
                }
                log.info("종료 전 Outbox 발행 완료. published={}, remaining={}, elapsedMs={}",
                        published, outboxEventRepository.countByPublishedAtIsNull(),
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt));
            } finally {
                publishLock.unlock();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("종료 전 Outbox 발행 중단(인터럽트). published={}", published);
        } catch (Exception e) {
            // 발행에 실패해도 종료는 계속 진행한다
            log.warn("종료 전 Outbox 발행 실패. published={}", published, e);
        }
    }

    private static long remainingNanos(long deadline) {
        return Math.max(0, deadline - System.nanoTime());
    }

    // ack 대기 시간
    private static long ackWaitNanos(long deadline) {
        long max = TimeUnit.SECONDS.toNanos(SEND_TIMEOUT_SECONDS);
        return deadline == NO_DEADLINE ? max : Math.min(max, remainingNanos(deadline));
    }

    // 발행 완료로 표시한 건수를 돌려준다. BATCH_SIZE보다 작으면 남은 이벤트가 없거나 발행이 실패한 것이다.
    // ack를 건마다 기다리지 않도록 모두 보낸 뒤 보낸 순서대로 ack를 확인한다.
    // 첫 실패 이후는 전송됐더라도 표시하지 않고 다음 회차에 다시 보낸다 (중복은 받는 쪽이 eventId로 거른다).
    private int publishBatch(long deadline) {
        List<OutboxEvent> events = outboxEventRepository.findTop100ByPublishedAtIsNullOrderByCreatedAtAsc();

        List<CompletableFuture<?>> acks = new ArrayList<>(events.size());
        for (OutboxEvent event : events) {
            CompletableFuture<?> ack = sendInOriginalTrace(event);
            acks.add(ack);
            if (ack.isCompletedExceptionally()) {
                break;   // 보내는 순간 실패했으면(브로커 연결 불가 등) 뒤 이벤트는 보내지 않는다
            }
        }

        for (int i = 0; i < acks.size(); i++) {
            OutboxEvent event = events.get(i);
            try {
                acks.get(i).get(ackWaitNanos(deadline), TimeUnit.NANOSECONDS);
            } catch (Exception e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                outboxEventRepository.increaseRetryCount(event.getId(), LocalDateTime.now(clock));
                log.warn("Outbox 발행 실패, 회차 중단. id={}, type={}, topic={}, retry={}",
                        event.getId(), event.getEventType(), event.getTopic(),
                        event.getRetryCount() + 1, e);
                return i; // 뒤 이벤트가 먼저 발행 완료로 표시되지 않도록 이번 회차 중단
            }
            LocalDateTime publishedAt = LocalDateTime.now(clock);
            outboxEventRepository.markPublished(event.getId(), publishedAt);
            outboxPublishMetrics.recordWait(event, publishedAt);
            outboxPublishMetrics.recordDwell(event, publishedAt);
            log.debug("Outbox 발행 완료. id={}, type={}", event.getId(), event.getEventType());
        }
        return events.size();
    }

    // 저장 시점의 trace를 부모로 span을 열어 발행 메시지가 원래 요청과 같은 traceId를 갖게 한다
    private CompletableFuture<?> sendInOriginalTrace(OutboxEvent event) {
        Span span;
        // 현재 span을 비우지 않으면 traceparent가 없거나 잘못됐을 때 스케줄러 span이 부모가 된다.
        // 스케줄러 span은 Tempo로 보내지 않으므로(InfrastructureSpanExportingPredicate) 부모 없는 조각이 남는다.
        try (Tracer.SpanInScope ignored = tracer.withSpan(null)) {
            span = propagator.extract(traceParentCarrier(event), Map::get)
                    .name("outbox publish")
                    .start();
        }
        CompletableFuture<?> ack;
        try (Tracer.SpanInScope ignored = tracer.withSpan(span)) {
            ack = send(event);
        }
        return ack.whenComplete((result, e) -> {
            if (e != null) {
                span.error(e);
            }
            span.end();
        });
    }

    private static Map<String, String> traceParentCarrier(OutboxEvent event) {
        String traceParent = event.getTraceParent();
        return traceParent == null ? Map.of() : Map.of(OutboxTraceListener.TRACEPARENT, traceParent);
    }

    // ack(acks=all)를 기다리지 않고 보낸다. 보내는 순간 난 예외도 실패한 future로 돌려 ack 실패와 같은 경로로 처리한다
    private CompletableFuture<?> send(OutboxEvent event) {
        try {
            return kafkaTemplate.send(toRecord(event));
        } catch (Exception e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    private ProducerRecord<String, String> toRecord(OutboxEvent event) {
        ProducerRecord<String, String> record =
                new ProducerRecord<>(event.getTopic(), event.getMessageKey(), event.getPayload());
        record.headers().add("eventId", event.getId().toString().getBytes(StandardCharsets.UTF_8));
        record.headers().add("eventType", event.getEventType().getBytes(StandardCharsets.UTF_8));
        return record;
    }
}
