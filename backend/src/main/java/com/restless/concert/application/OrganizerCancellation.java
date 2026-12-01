package com.restless.concert.application;

import java.time.Instant;

/** 공연 모듈이 보유한 회차 잠금 아래 티켓팅 취소 상태를 기록한다. */
public interface OrganizerCancellation {
    void cancelReservations(Long performanceId, Instant cancelledAt);
}
