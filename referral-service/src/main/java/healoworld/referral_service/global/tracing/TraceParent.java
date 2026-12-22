package healoworld.referral_service.global.tracing;

import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * DB에 저장하는 W3C traceparent 값의 엄격한 검증 규칙 (관측 전용, 업무 처리에 쓰지 않는다).
 * <p>
 * - 형식: version 00만 받는다. {@code 00-<traceId 소문자 hex 32>-<spanId 소문자 hex 16>-<flags hex 2>}, 모두 0인 ID는 무효
 * - flags는 2자리 hex면 모두 받고(01·03 등), 샘플링 여부는 최하위 비트(sampled)로만 판단한다
 * - tracestate·baggage는 다루지 않는다
 * - 어떤 입력에도 예외를 던지지 않는다. 검증 실패가 업무 처리를 막지 않게 한다
 */
public final class TraceParent {

    // trace_parent 컬럼 길이 (p_dead_letter_events, p_equipment_incidents)
    public static final int LENGTH = 55;

    private static final Pattern FORMAT = Pattern.compile("00-([0-9a-f]{32})-([0-9a-f]{16})-([0-9a-f]{2})");
    private static final String INVALID_TRACE_ID = "0".repeat(32);
    private static final String INVALID_SPAN_ID = "0".repeat(16);

    private TraceParent() {
    }

    public record Parsed(String traceId, String spanId, boolean sampled) {
    }

    /** 저장된 값(기존 데이터·잘못 저장된 값 포함)을 해석한다. 무효면 empty */
    public static Optional<Parsed> parse(String value) {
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

    /** 유효한 값이면 그대로, 아니면 null (저장 전 정규화용) */
    public static String validOrNull(String value) {
        return parse(value).isPresent() ? value : null;
    }
}
