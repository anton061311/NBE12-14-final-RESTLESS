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
    @DisplayName("차례가 오는 시각은 입장 번호가 내 번호에 닿는 가장 이른 시각이고, 이미 차례면 진입 시각이다")
    void admitAtIsFirstMomentLineReachesNumber() {
        assertThat(AdmissionLine.admitAtMs(40, 40, 10_000, 200)).isEqualTo(10_000);
        assertThat(AdmissionLine.admitAtMs(41, 40, 10_000, 200)).isEqualTo(10_005);
        assertThat(AdmissionLine.admitAtMs(240, 40, 10_000, 200)).isEqualTo(11_000);
        assertThat(AdmissionLine.admitAtMs(45, 40, 10_000, 3)).isEqualTo(10_000 + 1667);
        long at = AdmissionLine.admitAtMs(45, 40, 10_000, 3);
        assertThat(AdmissionLine.at(40, 10_000, at, 3)).isGreaterThanOrEqualTo(45);
        assertThat(AdmissionLine.at(40, 10_000, at - 1, 3)).isLessThan(45);
    }
}
