package com.restless.common.concurrency;

import java.time.Duration;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * ADR-0011 도메인별 동시 처리 상한. 서버 한 대 기준 값이다.
 * 꺼져 있으면 아무 요청도 막지 않는다.
 */
@ConfigurationProperties("restless.concurrency")
public record DomainConcurrencyProperties(boolean enabled, Map<Domain, Limit> limits) {
    public DomainConcurrencyProperties {
        limits = limits == null ? Map.of() : Map.copyOf(limits);
        if (enabled && limits.isEmpty()) {
            throw new IllegalArgumentException("restless.concurrency.enabled requires at least one limit");
        }
    }

    public enum Domain { DROP, FANMEETING, TICKETING, AUCTION }

    /**
     * @param maxConcurrent 동시에 처리하는 요청 수
     * @param maxWaiting    자리를 기다리는 요청 수. 넘으면 바로 거절한다
     * @param maxWait       자리를 기다리는 최대 시간
     */
    public record Limit(int maxConcurrent, int maxWaiting, Duration maxWait) {
        public Limit {
            if (maxConcurrent <= 0 || maxWaiting < 0 || maxWait == null || maxWait.isNegative()) {
                throw new IllegalArgumentException("restless.concurrency limit values are out of range");
            }
        }
    }
}
