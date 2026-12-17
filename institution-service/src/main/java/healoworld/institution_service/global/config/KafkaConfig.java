package healoworld.institution_service.global.config;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import healoworld.institution_service.global.exception.BaseException;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.slf4j.MDC;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.RecordInterceptor;
import org.springframework.util.backoff.FixedBackOff;
import tools.jackson.core.JacksonException;

@Configuration
public class KafkaConfig {

    private static final String[] MDC_HEADER_KEYS = {"eventId", "eventType"};
    public static final String FAILURE_SUMMARY_HEADER = "x-failure-summary";

    @Bean
    public DefaultErrorHandler kafkaErrorHandler(KafkaTemplate<String, String> kafkaTemplate) {
        // 실패한 메시지를 "원본토픽-dlt"의 같은 파티션으로 보낸다
        // 예외 메시지 원문·스택트레이스 헤더는 만들지 않고, 원본 레코드에 이미 있던 같은 헤더(중복 포함)도 지운다
        DeadLetterPublishingRecoverer recoverer = new SanitizingDeadLetterPublishingRecoverer(kafkaTemplate);
        // 대신 입력값이 없는 실패 요약을 싣는다. SingleRecordHeader라 원본에 같은 이름 헤더가 있으면 덮어쓴다
        recoverer.setHeadersFunction((record, ex) -> new RecordHeaders().add(new DeadLetterPublishingRecoverer.SingleRecordHeader(
                FAILURE_SUMMARY_HEADER, describe(ex).getBytes(StandardCharsets.UTF_8))));

        // 1초 간격으로 3번 재시도 (최초 시도 포함 총 4번)
        DefaultErrorHandler errorHandler = new DefaultErrorHandler(recoverer, new FixedBackOff(1000L, 3L));

        // 다시 해도 결과가 같은 예외는 재시도 없이 바로 DLT로
        errorHandler.addNotRetryableExceptions(
                IllegalArgumentException.class,
                JacksonException.class
        );
        
        return errorHandler;
    }

    // DLT 헤더에 남길 실패 원인. 메시지 본문(payload)과 일반 예외의 메시지는 쓰지 않는다
    // (검증 전 입력값이나 DB 제약 위반의 행 값이 들어갈 수 있다). 업무 예외는 고정 문구인 ErrorCode와 메시지를 쓴다
    // slot-service·referral-service KafkaConfig.describe와 같은 형식이다
    static String describe(Exception ex) {
        for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
            if (cause instanceof BaseException baseException) {
                return "BaseException errorCode=" + baseException.getErrorCode().name()
                        + " message=" + baseException.getErrorCode().getMessage();
            }
        }
        Throwable root = NestedExceptionUtils.getMostSpecificCause(ex);
        String description = root.getClass().getSimpleName();
        if (root instanceof SQLException sqlException && sqlException.getSQLState() != null) {
            description += " sqlState=" + sqlException.getSQLState();
        }
        return description;
    }

    /**
     * Kafka 메시지 헤더의 eventId, eventType을 MDC에 넣어 소비 중 남기는 로그에 함께 출력한다.
     * Boot가 {@code RecordInterceptor<Object, Object>} 타입 빈을 리스너 컨테이너에 자동 연결한다.
     */
    @Bean
    public RecordInterceptor<Object, Object> mdcRecordInterceptor() {
        return new RecordInterceptor<>() {
            @Override
            public ConsumerRecord<Object, Object> intercept(ConsumerRecord<Object, Object> record,
                                                            Consumer<Object, Object> consumer) {
                for (String key : MDC_HEADER_KEYS) {
                    Header header = record.headers().lastHeader(key);
                    if (header != null) {
                        MDC.put(key, new String(header.value(), StandardCharsets.UTF_8));
                    } else {
                        MDC.remove(key);
                    }
                }
                return record;
            }

            @Override
            public void afterRecord(ConsumerRecord<Object, Object> record, Consumer<Object, Object> consumer) {
                for (String key : MDC_HEADER_KEYS) {
                    MDC.remove(key);
                }
            }
        };
    }
}
