package com.restless.ticketing.infrastructure;

import org.testcontainers.containers.GenericContainer;

/**
 * 티켓팅 대기열 테스트가 같이 쓰는 Redis 컨테이너 (ADR-0010). 처음 부를 때만 띄우므로 다른 테스트는 컨테이너를 띄우지 않는다.
 * 드롭 Redis 실험의 {@code RedisTestContainer}와 같은 이미지를 쓰되, 도메인끼리 테스트 상태가 섞이지 않게 따로 둔다.
 */
public final class TicketQueueRedisContainer {
    private static GenericContainer<?> shared;

    private TicketQueueRedisContainer() {
    }

    public static synchronized String url() {
        if (shared == null) {
            shared = new GenericContainer<>("redis:7.2-alpine").withExposedPorts(6379);
            shared.start();
        }
        return "redis://" + shared.getHost() + ":" + shared.getMappedPort(6379);
    }
}
