package healoworld.referral_service.global.deadletter;

import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.Headers;

import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * DLT 레코드의 W3C traceparent를 검증해 저장·재사용한다 (관측 전용, 업무 처리에 쓰지 않는다).
 * <p>
 * - DLT 레코드의 traceparent는 DLT 발행 span(마지막 실패 시도의 자식)을 가리킨다. Spring Kafka가 발행할 때
 *   원본에서 복사된 같은 이름 헤더를 지우고 현재 span으로 다시 쓰기 때문이다 (KafkaRecordSenderContext)
 * - 형식: version 00만 받는다. {@code 00-<traceId 소문자 hex 32>-<spanId 소문자 hex 16>-<flags hex 2>}, 모두 0인 ID는 무효
 * - flags는 2자리 hex면 모두 받고(01·03 등), 샘플링 여부는 최하위 비트(sampled)로만 판단한다
 * - 헤더가 없거나 2개 이상(어느 쪽이 원인인지 모호)이거나 형식이 틀리면 null. tracestate·baggage는 보지 않는다
 * - Propagator.extract를 쓰지 않는다. 추출에 실패하면 현재 context로 대체되어 장애와 무관한 trace가 저장될 수 있다
 * - 어떤 입력에도 예외를 던지지 않는다. 검증 실패가 DLT 저장·재처리를 막지 않게 한다
 */
final class DeadLetterTraceParent {

    static final String HEADER = "traceparent";
    // DB 컬럼 p_dead_letter_events.trace_parent 길이와 같다
    static final int LENGTH = 55;

    private static final Pattern FORMAT = Pattern.compile("00-([0-9a-f]{32})-([0-9a-f]{16})-([0-9a-f]{2})");
    private static final String INVALID_TRACE_ID = "0".repeat(32);
    private static final String INVALID_SPAN_ID = "0".repeat(16);

    private DeadLetterTraceParent() {
    }

    record Parsed(String traceId, String spanId, boolean sampled) {
    }

    /** DLT 레코드 헤더에서 저장할 값을 고른다. 정확히 1개이고 유효할 때만 그 값, 아니면 null */
    static String fromHeaders(Headers headers) {
        try {
            if (headers == null) {
                return null;
            }
            Iterator<Header> values = headers.headers(HEADER).iterator();
            if (!values.hasNext()) {
                return null;
            }
            Header header = values.next();
            if (values.hasNext() || header.value() == null) {
                return null;
            }
            String value = new String(header.value(), StandardCharsets.UTF_8);
            return parse(value).isPresent() ? value : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** 저장된 값(기존 데이터·잘못 저장된 값 포함)을 Link용으로 해석한다. 무효면 empty */
    static Optional<Parsed> parse(String value) {
        if (value == null || value.length() != LENGTH) {
            return Optional.empty();
        }
        Matcher matcher = FORMAT.matcher(value);
        if (!matcher.matches()) {
            return Optional.empty();
        }
        String traceId = matcher.group(1);
        String spanId = matcher.group(2);
        if (INVALID_TRACE_ID.equals(traceId) || INVALID_SPAN_ID.equals(spanId)) {
            return Optional.empty();
        }
        boolean sampled = (Integer.parseInt(matcher.group(3), 16) & 0x01) == 0x01;
        return Optional.of(new Parsed(traceId, spanId, sampled));
    }
}
