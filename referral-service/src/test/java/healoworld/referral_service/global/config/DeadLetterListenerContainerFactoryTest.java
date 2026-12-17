package healoworld.referral_service.global.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.kafka.autoconfigure.KafkaProperties;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.listener.ConcurrentMessageListenerContainer;
import org.springframework.kafka.listener.ContainerProperties.AckMode;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.RecordInterceptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * DLT 전용 리스너 컨테이너 팩토리(KafkaConfig.deadLetterListenerContainerFactory)의 추적·로그 설정을 브로커 없이 확인한다.
 * <p>
 * - 이 팩토리는 Boot configurer를 거치지 않으므로, 기본 팩토리와 같은 observation 속성·MDC 인터셉터가 직접 적용됐는지 본다
 * - 추적 계측을 추가하면서 기존 처리 정책(ack mode 기본값, 무한 재시도 에러 핸들러)이 바뀌지 않았는지도 함께 본다
 * - 실제 브로커에서 traceparent를 이어받아 span을 만드는지는 DeadLetterListenerTracingIntegrationTest에서 확인한다
 */
class DeadLetterListenerContainerFactoryTest {

    private static final String DLT_TOPIC = "slot-results-dlt";

    private final KafkaConfig kafkaConfig = new KafkaConfig();
    private final RecordInterceptor<Object, Object> mdcRecordInterceptor = kafkaConfig.mdcRecordInterceptor();

    @Test
    @DisplayName("기본 팩토리와 같은 spring.kafka.listener.observation-enabled 값을 따라 DLT 컨테이너의 observation을 켜고 끈다")
    void observationFollowsListenerProperty() {
        assertThat(container(true).getContainerProperties().isObservationEnabled()).isTrue();
        assertThat(container(false).getContainerProperties().isObservationEnabled()).isFalse();
    }

    @Test
    @DisplayName("기본 팩토리와 같은 MDC RecordInterceptor(eventId·eventType)를 DLT 컨테이너에도 연결한다")
    void reusesMdcRecordInterceptor() {
        assertThat(container(true).getRecordInterceptor()).isSameAs(mdcRecordInterceptor);
    }

    @Test
    @DisplayName("추적 설정을 추가해도 ack mode는 기존과 같은 spring-kafka 기본값(BATCH)이고, 에러 핸들러는 DefaultErrorHandler 그대로다")
    void keepsExistingAckModeAndErrorHandler() {
        ConcurrentMessageListenerContainer<Object, Object> container = container(true);

        // 팩토리에서 ack mode를 지정하지 않으므로 spring-kafka 기본값이다 (기본 팩토리의 ack-mode: record는 적용하지 않는다)
        assertThat(container.getContainerProperties().getAckMode()).isEqualTo(AckMode.BATCH);
        // 10초 간격 무한 재시도(DLT 재전송 없음) 정책은 같은 생성 코드를 그대로 두었다. 대기 시간이 길어 재시도 동작 자체는 여기서 돌리지 않는다
        assertThat(container.getCommonErrorHandler()).isInstanceOf(DefaultErrorHandler.class);
    }

    @SuppressWarnings("unchecked")
    private ConcurrentMessageListenerContainer<Object, Object> container(boolean observationEnabled) {
        KafkaProperties kafkaProperties = new KafkaProperties();
        kafkaProperties.getListener().setObservationEnabled(observationEnabled);
        ConcurrentKafkaListenerContainerFactory<Object, Object> factory = kafkaConfig.deadLetterListenerContainerFactory(
                mock(ConsumerFactory.class), kafkaProperties, mdcRecordInterceptor);
        return factory.createContainer(DLT_TOPIC);
    }
}
