package com.restless.ticketing.application.queue;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("입장 번호 계산 (ADR-0010)")
class AdmissionLineTest {

    @Test
    @DisplayName("진입 때 입장 번호에서 초당 R명씩 늘고, 시계가 거꾸로 가도 줄지 않는다")
    void growsAtRate() {
        assertThat(AdmissionLine.at(40, 10_000, 10_000, 200)).isEqualTo(40);
        assertThat(AdmissionLine.at(40, 10_000, 10_999, 200)).isEqualTo(40 + 199);
        assertThat(AdmissionLine.at(40, 10_000, 12_000, 200)).isEqualTo(440);
        assertThat(AdmissionLine.at(40, 10_000, 9_000, 200)).isEqualTo(40);
    }

    @Test
    @DisplayName("차례까지 2초 이하면 1초, 10초 이하면 2초, 그보다 멀면 5초 뒤에 다시 본다")
    void pollsMoreOftenNearTurn() {
        assertThat(AdmissionLine.pollAfterMs(400, 200)).isEqualTo(1000);
        assertThat(AdmissionLine.pollAfterMs(401, 200)).isEqualTo(2000);
        assertThat(AdmissionLine.pollAfterMs(2000, 200)).isEqualTo(2000);
        assertThat(AdmissionLine.pollAfterMs(2001, 200)).isEqualTo(5000);
    }
}
