package com.restless.ticketing.application;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@DisplayName("구매 가능 정보 조회 트랜잭션 설정")
class TicketReservationQueryServiceTransactionTest {

    @Test
    @DisplayName("구매 가능 정보는 클래스의 읽기 전용·격리 수준 트랜잭션을 쓰지 않고 트랜잭션 없이 읽어 설정 왕복을 보내지 않는다 (#566, #580)")
    void availabilityRunsWithoutTransaction() throws Exception {
        Transactional tx = TicketReservationQueryService.class
                .getMethod("getAvailability", Long.class, Long.class)
                .getAnnotation(Transactional.class);

        assertThat(tx).isNotNull();
        assertThat(tx.propagation()).isEqualTo(Propagation.NOT_SUPPORTED);
    }
}
