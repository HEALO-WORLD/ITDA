package healoworld.referral_service.presentation.consumer;

import healoworld.referral_service.application.event.result.SlotResultMessage;
import healoworld.referral_service.application.event.result.SlotResultType;
import healoworld.referral_service.application.service.SlotResultService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.messaging.handler.annotation.Payload;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.util.Optional;
import java.util.UUID;

@RequiredArgsConstructor
@Slf4j
@Component
public class SlotResultConsumer {
    private final SlotResultService slotResultService;
    private final JsonMapper jsonMapper;

    static final String LISTENER_ID = "slotResultListener";

    // id는 테스트에서 컨테이너를 찾기 위한 것이다. idIsGroup = false라 소비 그룹은 spring.kafka.consumer.group-id 그대로다
    @KafkaListener(id = LISTENER_ID, idIsGroup = false, topics = "slot-results",
            concurrency = "${itda.kafka.slot-results.concurrency:3}")
    public void consume(@Header("eventId") String id,
                             @Header("eventType") String eventType,
                             @Payload String payload) {

        log.info("slot-results 수신. eventId={}, eventType={}", id, eventType);

        UUID eventId = parseEventId(id);

        Optional<SlotResultType> type = SlotResultType.from(eventType);
        if (type.isEmpty()) {
            log.warn("slot-results 알 수 없는 eventType, 처리 생략. eventId={}, eventType={}", id, eventType);
            return;
        }

        SlotResultMessage message = jsonMapper.readValue(payload, SlotResultMessage.class);
        log.debug("slot-results 파싱 완료. eventId={}, reservationId={}", id, message.reservationId());

        if (message.reservationId() == null) {
            if (type.get() == SlotResultType.SLOTS_BLOCKED) {
                log.info("예약 없는 슬롯 차단, 처리 생략. eventId={}, slotId={}", id, message.slotId());
                return;
            }
            throw new IllegalArgumentException("reservationId 누락. eventType=" + eventType);
        }

        slotResultService.handle(eventId, type.get(), message.reservationId());
    }

    // UUID.fromString은 실패 시 입력값을 예외 메시지에 넣는다 ("Invalid UUID string: <입력값>")
    // 입력값이 span 오류 정보·로그로 나가지 않게 고정 문구의 같은 예외 유형(재시도 제외)으로 바꾸고, 원래 예외는 cause로 잇지 않는다
    private static UUID parseEventId(String id) {
        try {
            return UUID.fromString(id);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("eventId 헤더가 UUID 형식이 아닙니다.");
        }
    }
}
