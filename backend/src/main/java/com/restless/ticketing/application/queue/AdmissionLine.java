package com.restless.ticketing.application.queue;

/**
 * 입장 번호 계산 (ADR-0010 Q2). 티켓팅 개념 없이 숫자만 다룬다.
 *
 * <p>진입 때 서버가 정한 입장 번호(lineAtEntry)와 그 시각에서 초당 rate씩 늘린다. 앞서 나가기 상한으로 기준점이
 * 옮겨지는 것은 이미 발급된 번호가 모두 입장 번호 안일 때뿐이다. 그래서 이 값이 내 번호 미만이면 실제 입장 번호도
 * 내 번호 미만이고, 이 값이 내 번호 이상이면 실제로도 차례가 왔다. 조회 때 저장소를 읽지 않아도 된다.
 */
public final class AdmissionLine {
    private AdmissionLine() {
    }

    public static long at(long lineAtEntry, long enteredAtMs, long nowMs, int ratePerSecond) {
        long elapsed = Math.max(0, nowMs - enteredAtMs);
        return lineAtEntry + Math.floorDiv(elapsed * ratePerSecond, 1000L);
    }

    /** 내 번호에 차례가 오는 가장 이른 시각(ms). 이미 차례면 진입 시각이다. 입장권 만료는 이 시각부터 센다. */
    public static long admitAtMs(long number, long lineAtEntry, long enteredAtMs, int ratePerSecond) {
        if (number <= lineAtEntry) return enteredAtMs;
        return enteredAtMs + Math.ceilDiv((number - lineAtEntry) * 1000L, ratePerSecond);
    }
}
