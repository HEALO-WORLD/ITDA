package healoworld.institution_service.global.config;

import healoworld.institution_service.global.exception.BaseException;
import healoworld.institution_service.global.exception.ErrorCode;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.header.Header;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.ListenerExecutionFailedException;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.kafka.support.SendResult;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 운영과 같은 KafkaConfig.kafkaErrorHandler()를 브로커 없이 실행해 DLT 헤더에 예외 메시지·스택트레이스·입력값이 남지 않는지 확인한다.
 * 재시도 횟수(1초×3)와 재시도 제외 예외 목록이 바뀌지 않았는지도 함께 본다.
 * <p>
 * 가상 마커만 쓴다 (실제 환자 정보 아님)
 */
class KafkaErrorHandlerDltHeaderTest {

    private static final String TOPIC = "equipment-availability";
    private static final String DLT = TOPIC + "-dlt";
    private static final String EVENT_ID = "6a1f3e2c-7d4b-4f1e-9a58-0c2d3b4e5f60";
    private static final String MARKER = "ITDA-VIRTUAL-MARKER-7f3c";

    @SuppressWarnings("unchecked")
    private final KafkaTemplate<String, String> kafkaTemplate = mock(KafkaTemplate.class);
    private final Consumer<?, ?> consumer = mock(Consumer.class);
    private final MessageListenerContainer container = mock(MessageListenerContainer.class);
    private final DefaultErrorHandler errorHandler = new KafkaConfig().kafkaErrorHandler(kafkaTemplate);

    @Test
    @DisplayName("DLT 헤더: 이번 실패의 예외 메시지·스택트레이스는 싣지 않고, 예외 클래스·원본 위치·실패 요약·원본 헤더는 남긴다")
    void dltHeadersAreSanitized() {
        givenDltSendSucceeds();
        ConsumerRecord<String, String> record = record();

        errorHandler.handleOne(listenerFailure(new IllegalArgumentException("형식 오류 " + MARKER)), record, consumer, container);

        ProducerRecord<String, String> dlt = sentToDlt();
        assertThat(dlt.headers().lastHeader(KafkaHeaders.DLT_EXCEPTION_MESSAGE)).isNull();
        assertThat(dlt.headers().lastHeader(KafkaHeaders.DLT_EXCEPTION_STACKTRACE)).isNull();
        assertThat(headerValue(dlt, KafkaHeaders.DLT_EXCEPTION_FQCN)).isEqualTo(ListenerExecutionFailedException.class.getName());
        assertThat(headerValue(dlt, KafkaHeaders.DLT_EXCEPTION_CAUSE_FQCN)).isEqualTo(IllegalArgumentException.class.getName());
        assertThat(headerValue(dlt, KafkaHeaders.DLT_ORIGINAL_TOPIC)).isEqualTo(TOPIC);
        assertThat(ByteBuffer.wrap(dlt.headers().lastHeader(KafkaHeaders.DLT_ORIGINAL_PARTITION).value()).getInt()).isEqualTo(2);
        assertThat(ByteBuffer.wrap(dlt.headers().lastHeader(KafkaHeaders.DLT_ORIGINAL_OFFSET).value()).getLong()).isEqualTo(211L);
        assertThat(headerValue(dlt, KafkaConfig.FAILURE_SUMMARY_HEADER)).isEqualTo("IllegalArgumentException");
        assertThat(headerValue(dlt, "eventId")).isEqualTo(EVENT_ID);
        assertThat(headerValue(dlt, "eventType")).isEqualTo("EquipmentAvailabilityChanged");
        assertThat(dlt.topic()).isEqualTo(DLT);
        assertThat(dlt.partition()).isEqualTo(2);
        assertThat(dlt.key()).isEqualTo(record.key());
        assertThat(dlt.value()).isEqualTo(record.value());
        assertNoHeaderContains(dlt, MARKER);
    }

    @Test
    @DisplayName("DLT 헤더: 원본에 이미 있던 예외 메시지·스택트레이스 헤더(값·키, 중복 포함)를 모두 지우고, 실패 요약은 1개로 덮어쓴다")
    void preExistingSensitiveExceptionHeadersAreRemoved() {
        givenDltSendSucceeds();
        ConsumerRecord<String, String> record = record();
        String traceparent = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
        record.headers().add("traceparent", traceparent.getBytes(StandardCharsets.UTF_8));
        for (int i = 0; i < 2; i++) {
            for (String name : SanitizingDeadLetterPublishingRecoverer.SENSITIVE_EXCEPTION_HEADERS) {
                record.headers().add(name, (MARKER + " 이전 실패 " + i).getBytes(StandardCharsets.UTF_8));
            }
            record.headers().add(KafkaConfig.FAILURE_SUMMARY_HEADER, (MARKER + " 이전 요약").getBytes(StandardCharsets.UTF_8));
        }

        errorHandler.handleOne(listenerFailure(new IllegalArgumentException("형식 오류")), record, consumer, container);

        ProducerRecord<String, String> dlt = sentToDlt();
        for (String name : List.of(KafkaHeaders.DLT_EXCEPTION_MESSAGE, KafkaHeaders.DLT_EXCEPTION_STACKTRACE,
                KafkaHeaders.DLT_KEY_EXCEPTION_MESSAGE, KafkaHeaders.DLT_KEY_EXCEPTION_STACKTRACE)) {
            assertThat(dlt.headers().headers(name)).as(name).isEmpty();
        }
        assertThat(dlt.headers().headers(KafkaConfig.FAILURE_SUMMARY_HEADER)).hasSize(1);
        assertThat(headerValue(dlt, "traceparent")).isEqualTo(traceparent);
        assertNoHeaderContains(dlt, MARKER);
    }

    @Test
    @DisplayName("실패 요약: 업무 예외는 ErrorCode와 고정 메시지, 그 외는 가장 안쪽 원인의 클래스 이름만 쓴다 (예외 메시지는 쓰지 않는다)")
    void failureSummary() {
        assertThat(KafkaConfig.describe(listenerFailure(new BaseException(ErrorCode.DUPLICATE_LOGIN_ID))))
                .isEqualTo("BaseException errorCode=DUPLICATE_LOGIN_ID message=이미 사용 중인 아이디입니다.");
        assertThat(KafkaConfig.describe(listenerFailure(new IllegalStateException("바깥 " + MARKER,
                new DataIntegrityViolationException("Key (name)=(" + MARKER + ") already exists")))))
                .isEqualTo("DataIntegrityViolationException");
    }

    @Test
    @DisplayName("재시도 정책은 그대로다: 재시도 가능한 예외는 최초 포함 4번째 실패에서 DLT, IllegalArgumentException은 첫 실패에서 DLT")
    void retryPolicyIsUnchanged() {
        givenDltSendSucceeds();
        Exception retryable = listenerFailure(new IllegalStateException("처리 실패"));
        List<Boolean> recovered = new ArrayList<>();
        for (int attempt = 0; attempt < 4; attempt++) {
            recovered.add(errorHandler.handleOne(retryable, record(), consumer, container));
        }
        assertThat(recovered).containsExactly(false, false, false, true);

        assertThat(errorHandler.handleOne(listenerFailure(new IllegalArgumentException("형식 오류")),
                record(), consumer, container)).isTrue();
        verify(kafkaTemplate, times(2)).send(any(ProducerRecord.class));
    }

    private static void assertNoHeaderContains(ProducerRecord<String, String> record, String marker) {
        record.headers().forEach(header -> assertThat(new String(header.value(), StandardCharsets.UTF_8))
                .as("header " + header.key()).doesNotContain(marker));
    }

    private static String headerValue(ProducerRecord<String, String> record, String key) {
        Header header = record.headers().lastHeader(key);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }

    private void givenDltSendSucceeds() {
        @SuppressWarnings("unchecked")
        SendResult<String, String> result = mock(SendResult.class);
        when(kafkaTemplate.send(any(ProducerRecord.class))).thenReturn(CompletableFuture.completedFuture(result));
        when(consumer.partitionsFor(eq(DLT), any(Duration.class))).thenReturn(List.of(
                new PartitionInfo(DLT, 0, null, null, null),
                new PartitionInfo(DLT, 1, null, null, null),
                new PartitionInfo(DLT, 2, null, null, null)));
    }

    @SuppressWarnings("unchecked")
    private ProducerRecord<String, String> sentToDlt() {
        ArgumentCaptor<ProducerRecord<String, String>> captor = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(kafkaTemplate, times(1)).send(captor.capture());
        return captor.getValue();
    }

    private static Exception listenerFailure(Exception cause) {
        return new ListenerExecutionFailedException("listener failed", cause);
    }

    // 본문에 마커가 있어도 DLT payload는 재처리용 원본이라 그대로 간다 (헤더와 따로 본다)
    private static ConsumerRecord<String, String> record() {
        ConsumerRecord<String, String> record =
                new ConsumerRecord<>(TOPIC, 2, 211L, "equipment-key", "{\"reason\":\"" + MARKER + "\"}");
        record.headers().add("eventId", EVENT_ID.getBytes(StandardCharsets.UTF_8));
        record.headers().add("eventType", "EquipmentAvailabilityChanged".getBytes(StandardCharsets.UTF_8));
        return record;
    }
}
