package healoworld.slot_service.presentation.consumer;

import healoworld.slot_service.application.event.command.BookSlotEvent;
import healoworld.slot_service.application.event.command.HoldRequestedEvent;
import healoworld.slot_service.application.event.command.ReleaseHoldEvent;
import healoworld.slot_service.application.event.command.ReleaseSlotEvent;
import healoworld.slot_service.application.service.SlotCommandHandler;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class SlotCommandConsumerTest {

    @Mock
    private SlotCommandHandler slotCommandHandler;

    private SlotCommandConsumer consumer;

    private SimpleMeterRegistry meterRegistry;

    private final UUID eventId = UUID.randomUUID();
    private final UUID slotId = UUID.randomUUID();
    private final UUID reservationId = UUID.randomUUID();
    private final UUID referralId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        consumer = new SlotCommandConsumer(slotCommandHandler, JsonMapper.builder().build(), meterRegistry);
    }

    @Test
    void 핸들러가_끝나면_eventType별_처리_시간을_success로_기록한다() {
        consumer.consume(record(slotId.toString(), "HoldRequested", holdRequestedJson(slotId)));
        consumer.consume(record(slotId.toString(), "BookSlot", bookSlotJson(slotId)));

        assertThat(commandTimer("HoldRequested", "success").count()).isEqualTo(1);
        assertThat(commandTimer("BookSlot", "success").count()).isEqualTo(1);
    }

    @Test
    void 핸들러가_예외를_던지면_error로_기록하고_예외는_그대로_던진다() {
        doThrow(new IllegalStateException("DB 오류")).when(slotCommandHandler).handleReleaseHold(any());

        assertThatThrownBy(() -> consumer.consume(record(slotId.toString(), "ReleaseHold", commandJson("ReleaseHold", slotId))))
                .isInstanceOf(IllegalStateException.class);

        assertThat(commandTimer("ReleaseHold", "error").count()).isEqualTo(1);
        assertThat(meterRegistry.find(SlotCommandConsumer.COMMAND_DURATION).tag("outcome", "success").timer()).isNull();
    }

    @Test
    void 메시지_검증에_실패하면_처리_시간을_기록하지_않는다() {
        assertThatThrownBy(() -> consumer.consume(record(slotId.toString(), "HoldRequested", "{not-json")));

        assertThat(meterRegistry.find(SlotCommandConsumer.COMMAND_DURATION).timer()).isNull();
    }

    private Timer commandTimer(String type, String outcome) {
        Timer timer = meterRegistry.find(SlotCommandConsumer.COMMAND_DURATION)
                .tag("type", type).tag("outcome", outcome).timer();
        assertThat(timer).isNotNull();
        return timer;
    }

    @Test
    void HoldRequested를_읽어_핸들러로_넘긴다() {
        consumer.consume(record(slotId.toString(), "HoldRequested", holdRequestedJson(slotId)));

        ArgumentCaptor<HoldRequestedEvent> captor = ArgumentCaptor.forClass(HoldRequestedEvent.class);
        verify(slotCommandHandler).handleHoldRequested(captor.capture());
        HoldRequestedEvent event = captor.getValue();

        assertThat(event.eventId()).isEqualTo(eventId);
        assertThat(event.slotId()).isEqualTo(slotId);
        assertThat(event.reservationId()).isEqualTo(reservationId);
        assertThat(event.occurredAt()).isEqualTo(LocalDateTime.of(2026, 11, 2, 10, 0));
    }

    @Test
    void Slot이_쓰지_않는_referralId가_포함돼도_예외_없이_처리한다() {
        assertThat(holdRequestedJson(slotId)).contains("referralId");

        consumer.consume(record(slotId.toString(), "HoldRequested", holdRequestedJson(slotId)));

        verify(slotCommandHandler).handleHoldRequested(any());
    }

    @Test
    void 지원하지_않는_eventType이면_IllegalArgumentException() {
        assertThatThrownBy(() -> consumer.consume(record(slotId.toString(), "Unknown", holdRequestedJson(slotId))))
                .isInstanceOf(IllegalArgumentException.class);
        verify(slotCommandHandler, never()).handleHoldRequested(any());
    }

    @Test
    void eventType_헤더가_없으면_IllegalArgumentException() {
        assertThatThrownBy(() -> consumer.consume(record(slotId.toString(), null, holdRequestedJson(slotId))))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void JSON이_깨져_있으면_JacksonException() {
        assertThatThrownBy(() -> consumer.consume(record(slotId.toString(), "HoldRequested", "{not-json")))
                .isInstanceOf(JacksonException.class);
    }

    @Test
    void 필수_필드가_없으면_IllegalArgumentException() {
        String json = """
                {"eventId":"%s","eventType":"HoldRequested","slotId":"%s"}
                """.formatted(eventId, slotId);

        assertThatThrownBy(() -> consumer.consume(record(slotId.toString(), "HoldRequested", json)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void 메시지_키와_slotId가_다르면_IllegalArgumentException() {
        String otherKey = UUID.randomUUID().toString();

        assertThatThrownBy(() -> consumer.consume(record(otherKey, "HoldRequested", holdRequestedJson(slotId))))
                .isInstanceOf(IllegalArgumentException.class);
        verify(slotCommandHandler, never()).handleHoldRequested(any());
    }

    @Test
    void BookSlot을_읽어_핸들러로_넘긴다() {
        consumer.consume(record(slotId.toString(), "BookSlot", bookSlotJson(slotId)));

        ArgumentCaptor<BookSlotEvent> captor = ArgumentCaptor.forClass(BookSlotEvent.class);
        verify(slotCommandHandler).handleBookSlot(captor.capture());
        BookSlotEvent event = captor.getValue();

        assertThat(event.eventId()).isEqualTo(eventId);
        assertThat(event.slotId()).isEqualTo(slotId);
        assertThat(event.reservationId()).isEqualTo(reservationId);
        assertThat(event.occurredAt()).isEqualTo(LocalDateTime.of(2026, 11, 2, 10, 0));
        verify(slotCommandHandler, never()).handleHoldRequested(any());
    }

    @Test
    void BookSlot_필수_필드가_없으면_IllegalArgumentException() {
        String json = """
                {"eventId":"%s","eventType":"BookSlot","slotId":"%s"}
                """.formatted(eventId, slotId);

        assertThatThrownBy(() -> consumer.consume(record(slotId.toString(), "BookSlot", json)))
                .isInstanceOf(IllegalArgumentException.class);
        verify(slotCommandHandler, never()).handleBookSlot(any());
    }

    @Test
    void BookSlot_메시지_키와_slotId가_다르면_IllegalArgumentException() {
        String otherKey = UUID.randomUUID().toString();

        assertThatThrownBy(() -> consumer.consume(record(otherKey, "BookSlot", bookSlotJson(slotId))))
                .isInstanceOf(IllegalArgumentException.class);
        verify(slotCommandHandler, never()).handleBookSlot(any());
    }

    @Test
    void ReleaseHold를_읽어_핸들러로_넘긴다() {
        consumer.consume(record(slotId.toString(), "ReleaseHold", commandJson("ReleaseHold", slotId)));

        ArgumentCaptor<ReleaseHoldEvent> captor = ArgumentCaptor.forClass(ReleaseHoldEvent.class);
        verify(slotCommandHandler).handleReleaseHold(captor.capture());
        ReleaseHoldEvent event = captor.getValue();

        assertThat(event.eventId()).isEqualTo(eventId);
        assertThat(event.slotId()).isEqualTo(slotId);
        assertThat(event.reservationId()).isEqualTo(reservationId);
        verify(slotCommandHandler, never()).handleReleaseSlot(any());
    }

    @Test
    void ReleaseSlot을_읽어_핸들러로_넘긴다() {
        consumer.consume(record(slotId.toString(), "ReleaseSlot", commandJson("ReleaseSlot", slotId)));

        ArgumentCaptor<ReleaseSlotEvent> captor = ArgumentCaptor.forClass(ReleaseSlotEvent.class);
        verify(slotCommandHandler).handleReleaseSlot(captor.capture());
        ReleaseSlotEvent event = captor.getValue();

        assertThat(event.eventId()).isEqualTo(eventId);
        assertThat(event.slotId()).isEqualTo(slotId);
        assertThat(event.reservationId()).isEqualTo(reservationId);
        verify(slotCommandHandler, never()).handleReleaseHold(any());
    }

    @Test
    void ReleaseHold_필수_필드가_없으면_IllegalArgumentException() {
        String json = """
                {"eventId":"%s","eventType":"ReleaseHold","slotId":"%s"}
                """.formatted(eventId, slotId);

        assertThatThrownBy(() -> consumer.consume(record(slotId.toString(), "ReleaseHold", json)))
                .isInstanceOf(IllegalArgumentException.class);
        verify(slotCommandHandler, never()).handleReleaseHold(any());
    }

    @Test
    void ReleaseSlot_메시지_키와_slotId가_다르면_IllegalArgumentException() {
        String otherKey = UUID.randomUUID().toString();

        assertThatThrownBy(() -> consumer.consume(record(otherKey, "ReleaseSlot", commandJson("ReleaseSlot", slotId))))
                .isInstanceOf(IllegalArgumentException.class);
        verify(slotCommandHandler, never()).handleReleaseSlot(any());
    }

    // 예외 메시지는 span 오류 정보(exception.message·status)와 로그로 그대로 나간다
    // 검증되지 않은 입력(헤더·키·본문)에 넣은 가상 마커가 예외 메시지·cause 어디에도 남지 않아야 한다
    private static final String MARKER = "ITDA-VIRTUAL-MARKER-7f3c";

    @Test
    void 지원하지_않는_eventType_값은_예외_메시지에_넣지_않는다() {
        assertNoMarker(() -> consumer.consume(record(slotId.toString(), "Unknown-" + MARKER, holdRequestedJson(slotId))));
    }

    @Test
    void 필수_필드가_없을_때_메시지_본문을_예외_메시지에_넣지_않는다() {
        String json = """
                {"eventId":"%s","eventType":"HoldRequested","slotId":"%s","memo":"%s"}
                """.formatted(eventId, slotId, MARKER);

        assertNoMarker(() -> consumer.consume(record(slotId.toString(), "HoldRequested", json)));
    }

    @Test
    void 메시지_키가_다를_때_키와_slotId를_예외_메시지에_넣지_않는다() {
        Throwable thrown = assertNoMarker(() -> consumer.consume(record(MARKER, "HoldRequested", holdRequestedJson(slotId))));

        assertThat(thrown.getMessage()).doesNotContain(slotId.toString());
    }

    private static Throwable assertNoMarker(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        Throwable thrown = org.assertj.core.api.Assertions.catchThrowable(call);
        assertThat(thrown).isInstanceOf(IllegalArgumentException.class).hasNoCause();
        assertThat(thrown.getMessage()).doesNotContain(MARKER);
        assertThat(thrown.toString()).doesNotContain(MARKER);
        return thrown;
    }

    // eventType만 다른 명령 JSON. Referral이 보내는 referralId도 포함한다
    private String commandJson(String eventType, UUID slotId) {
        return """
                {"eventId":"%s","eventType":"%s","occurredAt":"2026-11-02T10:00:00",
                 "slotId":"%s","reservationId":"%s","referralId":"%s"}
                """.formatted(eventId, eventType, slotId, reservationId, referralId);
    }

    // Referral이 보내는 referralId도 포함한다. Slot은 이 필드를 무시한다
    private String bookSlotJson(UUID slotId) {
        return """
                {"eventId":"%s","eventType":"BookSlot","occurredAt":"2026-11-02T10:00:00",
                 "slotId":"%s","reservationId":"%s","referralId":"%s"}
                """.formatted(eventId, slotId, reservationId, referralId);
    }

    // Referral은 referralId를 함께 보낸다. Slot은 이 필드를 받지 않으므로 무시되어야 한다
    private String holdRequestedJson(UUID slotId) {
        return """
                {"eventId":"%s","eventType":"HoldRequested","occurredAt":"2026-11-02T10:00:00",
                 "slotId":"%s","reservationId":"%s","referralId":"%s"}
                """.formatted(eventId, slotId, reservationId, referralId);
    }

    private ConsumerRecord<String, String> record(String key, String eventType, String value) {
        ConsumerRecord<String, String> record = new ConsumerRecord<>("slot-commands", 0, 0L, key, value);
        record.headers().add("eventId", eventId.toString().getBytes(StandardCharsets.UTF_8));
        if (eventType != null) {
            record.headers().add("eventType", eventType.getBytes(StandardCharsets.UTF_8));
        }
        return record;
    }
}
