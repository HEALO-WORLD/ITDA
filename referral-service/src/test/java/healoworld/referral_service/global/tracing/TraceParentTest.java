package healoworld.referral_service.global.tracing;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class TraceParentTest {

    private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String SPAN_ID = "00f067aa0ba902b7";
    private static final String VALID = "00-" + TRACE_ID + "-" + SPAN_ID + "-01";

    @Test
    @DisplayName("유효한 값은 traceId·spanId·sampled로 해석하고 그대로 저장 대상이 된다")
    void parsesValid() {
        assertThat(VALID).hasSize(TraceParent.LENGTH);
        assertThat(TraceParent.parse(VALID)).hasValueSatisfying(parsed -> {
            assertThat(parsed.traceId()).isEqualTo(TRACE_ID);
            assertThat(parsed.spanId()).isEqualTo(SPAN_ID);
            assertThat(parsed.sampled()).isTrue();
        });
        assertThat(TraceParent.validOrNull(VALID)).isEqualTo(VALID);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            "01-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01",          // version 00만
            "00-4BF92F3577B34DA6A3CE929D0E0E4736-00f067aa0ba902b7-01",          // 대문자
            "00-00000000000000000000000000000000-00f067aa0ba902b7-01",          // 0 traceId
            "00-4bf92f3577b34da6a3ce929d0e0e4736-0000000000000000-01",          // 0 spanId
            "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-zz",          // flags hex 아님
            "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01-extra",    // 길이 초과
            "00-4bf92f3577b34da6a3ce929d0e0e473-00f067aa0ba902b7-01",           // 길이 부족
            "00_4bf92f3577b34da6a3ce929d0e0e4736_00f067aa0ba902b7_01"           // 구분자
    })
    @DisplayName("형식이 틀린 값은 해석하지 않고 저장하지 않는다 (예외 없음)")
    void rejectsInvalid(String value) {
        assertThat(TraceParent.parse(value)).isEmpty();
        assertThat(TraceParent.validOrNull(value)).isNull();
    }

    @ParameterizedTest
    @CsvSource({"00,false", "01,true", "02,false", "03,true", "ff,true"})
    @DisplayName("sampled는 flags의 최하위 비트로만 판단한다")
    void sampledBit(String flags, boolean sampled) {
        assertThat(TraceParent.parse("00-" + TRACE_ID + "-" + SPAN_ID + "-" + flags))
                .hasValueSatisfying(parsed -> assertThat(parsed.sampled()).isEqualTo(sampled));
    }
}
