package healoworld.referral_service.global.deadletter;

import org.apache.kafka.common.header.internals.RecordHeaders;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

class DeadLetterTraceParentTest {

    private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String SPAN_ID = "00f067aa0ba902b7";
    private static final String VALID = "00-" + TRACE_ID + "-" + SPAN_ID + "-01";

    // ── DLT 레코드 헤더에서 저장값 고르기 ──

    @Test
    @DisplayName("traceparent 헤더가 정확히 1개이고 유효하면 원문 그대로 저장값이 된다")
    void singleValidHeader() {
        assertThat(DeadLetterTraceParent.fromHeaders(headers(VALID))).isEqualTo(VALID);
        assertThat(VALID).hasSize(DeadLetterTraceParent.LENGTH);
    }

    @Test
    @DisplayName("traceparent 헤더가 없으면(또는 헤더 자체가 null이면) null")
    void missingHeader() {
        RecordHeaders headers = new RecordHeaders();
        headers.add("eventId", "e-1".getBytes(StandardCharsets.UTF_8));

        assertThat(DeadLetterTraceParent.fromHeaders(headers)).isNull();
        assertThat(DeadLetterTraceParent.fromHeaders(null)).isNull();
    }

    @Test
    @DisplayName("traceparent 헤더가 2개 이상이면 어느 쪽이 원인인지 모호하므로 같은 값이어도 null")
    void duplicateHeaders() {
        String other = "00-" + "a".repeat(32) + "-" + "b".repeat(16) + "-01";

        assertThat(DeadLetterTraceParent.fromHeaders(headers(VALID, other))).isNull();
        assertThat(DeadLetterTraceParent.fromHeaders(headers(VALID, VALID))).isNull();
    }

    @Test
    @DisplayName("값이 null인 헤더, UTF-8이 아닌 바이트는 예외 없이 null")
    void nullOrBinaryValue() {
        RecordHeaders nullValue = new RecordHeaders();
        nullValue.add(DeadLetterTraceParent.HEADER, null);
        RecordHeaders binary = new RecordHeaders();
        binary.add(DeadLetterTraceParent.HEADER, new byte[]{(byte) 0xff, (byte) 0xfe, 0x00, 0x2d});

        assertThat(DeadLetterTraceParent.fromHeaders(nullValue)).isNull();
        assertThat(DeadLetterTraceParent.fromHeaders(binary)).isNull();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            // 길이·구분자
            "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-0",
            "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-011",
            "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7",
            "00_4bf92f3577b34da6a3ce929d0e0e4736_00f067aa0ba902b7_01",
            " 00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-0",
            "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01-extra",
            // 대문자·hex가 아닌 문자
            "00-4BF92F3577B34DA6A3CE929D0E0E4736-00f067aa0ba902b7-01",
            "00-4bf92f3577b34da6a3ce929d0e0e473g-00f067aa0ba902b7-01",
            "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-0g",
            // version 00이 아님 (ff는 W3C에서 무효, 그 외 버전도 받지 않는다)
            "ff-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01",
            "01-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01",
            // 모두 0인 ID
            "00-00000000000000000000000000000000-00f067aa0ba902b7-01",
            "00-4bf92f3577b34da6a3ce929d0e0e4736-0000000000000000-01",
            // traceparent가 아닌 값
            "garbage"
    })
    @DisplayName("형식·길이·ID가 유효하지 않으면 저장하지 않고(null) Link 대상도 아니다")
    void invalidValues(String value) {
        assertThat(DeadLetterTraceParent.parse(value)).isEmpty();
        if (value != null) {
            assertThat(DeadLetterTraceParent.fromHeaders(headers(value))).isNull();
        }
    }

    // ── flags: 전체 값이 아니라 sampled 비트(최하위 비트)로만 판단한다 ──

    @ParameterizedTest
    @CsvSource({
            "00, false",
            "01, true",
            "02, false",   // random trace-id 플래그만
            "03, true",    // sampled + random trace-id (이 프로젝트의 새 trace에서 실제로 나온다)
            "80, false",
            "ff, true",
            "fe, false"
    })
    @DisplayName("2자리 hex flags는 모두 유효하고, sampled는 최하위 비트로 정한다")
    void sampledBit(String flags, boolean sampled) {
        String value = "00-" + TRACE_ID + "-" + SPAN_ID + "-" + flags;

        assertThat(DeadLetterTraceParent.fromHeaders(headers(value))).isEqualTo(value);
        assertThat(DeadLetterTraceParent.parse(value)).hasValueSatisfying(parsed -> {
            assertThat(parsed.traceId()).isEqualTo(TRACE_ID);
            assertThat(parsed.spanId()).isEqualTo(SPAN_ID);
            assertThat(parsed.sampled()).isEqualTo(sampled);
        });
    }

    private static RecordHeaders headers(String... traceparents) {
        RecordHeaders headers = new RecordHeaders();
        headers.add("eventId", "e-1".getBytes(StandardCharsets.UTF_8));
        for (String traceparent : traceparents) {
            headers.add(DeadLetterTraceParent.HEADER, traceparent.getBytes(StandardCharsets.UTF_8));
        }
        return headers;
    }
}
