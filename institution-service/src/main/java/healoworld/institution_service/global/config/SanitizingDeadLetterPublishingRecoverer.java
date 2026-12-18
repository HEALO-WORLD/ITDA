package healoworld.institution_service.global.config;

import java.util.List;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.Headers;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.support.KafkaHeaders;

/**
 * DLT로 보내는 레코드에서 예외 메시지·스택트레이스 헤더를 모두 지운 뒤 발행한다.
 * <p>
 * excludeHeader(EX_MSG, EX_STACKTRACE)는 "이번 실패의 헤더를 새로 만들지 않는 것"만 막는다.
 * DLT 레코드 헤더는 원본 레코드 헤더를 복사해 시작하는데, 제외된 헤더는 기존 값을 지우는 단계(stripPreviousExceptionHeaders)도
 * 건너뛰므로 원본에 이미 실려 있던 같은 이름의 헤더(다른 경로에서 DLT를 거쳐 다시 들어온 메시지 등)는 그대로 남는다.
 * 그래서 모든 DLT 헤더가 정해진 뒤 호출되는 createProducerRecord에서 값·키 예외의 메시지·스택트레이스 헤더를 같은 이름 전부 지운다.
 * <p>
 * 남기는 것: 예외 클래스(FQCN·원인 FQCN), 원본 위치(topic·partition·offset 등), 원본 헤더(eventId·eventType·traceparent),
 * 실패 요약(x-failure-summary), 원본 key·payload. 재시도·DLT 대상·전송 방식은 부모 클래스 그대로다.
 */
class SanitizingDeadLetterPublishingRecoverer extends DeadLetterPublishingRecoverer {

    // 예외 메시지(입력값이 들어갈 수 있음)와 스택트레이스(cause 메시지 포함)를 싣는 Spring Kafka 기본 DLT 헤더
    static final List<String> SENSITIVE_EXCEPTION_HEADERS = List.of(
            KafkaHeaders.DLT_EXCEPTION_MESSAGE,
            KafkaHeaders.DLT_EXCEPTION_STACKTRACE,
            KafkaHeaders.DLT_KEY_EXCEPTION_MESSAGE,
            KafkaHeaders.DLT_KEY_EXCEPTION_STACKTRACE
    );

    SanitizingDeadLetterPublishingRecoverer(KafkaOperations<?, ?> template) {
        super(template);
        // 이번 실패의 메시지·스택트레이스 헤더는 처음부터 만들지 않는다
        excludeHeader(HeaderNames.HeadersToAdd.EX_MSG, HeaderNames.HeadersToAdd.EX_STACKTRACE);
    }

    @Override
    protected ProducerRecord<Object, Object> createProducerRecord(ConsumerRecord<?, ?> record,
            TopicPartition topicPartition, Headers headers, byte[] key, byte[] value) {
        // Headers.remove는 같은 이름의 헤더를 모두 지운다 (중복 헤더 포함)
        for (String header : SENSITIVE_EXCEPTION_HEADERS) {
            headers.remove(header);
        }
        return super.createProducerRecord(record, topicPartition, headers, key, value);
    }
}
