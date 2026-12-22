package healoworld.referral_service.global.deadletter;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.UUID;

@Entity
@Table(name = "p_dead_letter_events",
        uniqueConstraints = @UniqueConstraint(name = "uk_dead_letter_original",
                columnNames = {"original_topic", "original_partition", "original_offset"}),
        indexes = @Index(name = "idx_dead_letter_status_created", columnList = "dead_letter_status, created_at"))
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class DeadLetterEvent {
    @Id
    private UUID id;

    @Column(nullable = false)
    private String originalTopic;

    @Column(nullable = false)
    private int originalPartition;

    @Column(nullable = false)
    private long originalOffset;

    private String messageKey;

    private String eventId;

    private String eventType;

    @Column(columnDefinition = "text")
    private String payload;

    private String exceptionClass;

    @Column(columnDefinition = "text")
    private String failureSummary;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private DeadLetterStatus deadLetterStatus;

    @Column(nullable = false)
    private LocalDateTime createdAt;

    private LocalDateTime resolvedAt;

    private UUID resolvedBy;

    // DLT 레코드의 W3C traceparent(DLT 발행 span). 재처리 span이 최초 장애 trace로 Span Link를 걸 때만 쓴다
    // 검증을 통과한 값만 저장하고, 없거나 모호·무효하면 NULL이다 (이 컬럼 추가 전 행도 NULL)
    @Column(name = "trace_parent", length = DeadLetterTraceParent.LENGTH)
    private String traceParent;

    public static DeadLetterEvent create(String originalTopic, int originalPartition, long originalOffset,
                                         String messageKey, String eventId, String eventType, String payload,
                                         String exceptionClass, String failureSummary, String traceParent
    ) {
        DeadLetterEvent e = new DeadLetterEvent();
        e.id = UUID.randomUUID();
        e.originalTopic = originalTopic;
        e.originalPartition = originalPartition;
        e.originalOffset = originalOffset;
        e.messageKey = messageKey;
        e.eventId = eventId;
        e.eventType = eventType;
        e.payload = payload;
        e.exceptionClass = exceptionClass;
        e.failureSummary = failureSummary;
        e.traceParent = traceParent;
        e.deadLetterStatus = DeadLetterStatus.PENDING;
        e.createdAt = LocalDateTime.now();

        return e;
    }

    public boolean isPending() {
        return deadLetterStatus == DeadLetterStatus.PENDING;
    }

    public void markIgnored(UUID adminId) {
        resolve(DeadLetterStatus.IGNORED, adminId);
    }

    public void markReprocessed(UUID adminId) {
        resolve(DeadLetterStatus.REPROCESSED, adminId);
    }

    private void resolve(DeadLetterStatus status, UUID adminId) {
        this.resolvedAt = LocalDateTime.now();
        this.resolvedBy = adminId;
        this.deadLetterStatus = status;
    }
}
