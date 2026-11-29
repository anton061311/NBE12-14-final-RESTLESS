package com.restless.ticketing.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import io.lettuce.core.RedisClient;
import io.lettuce.core.api.StatefulRedisConnection;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

@DisplayName("티켓팅 대기열 Redis 연결 설정 (ADR-0010)")
class TicketQueueRedisConfigTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(TicketQueueRedisConfig.class);

    @Test
    @DisplayName("대기열이 꺼져 있으면(기본값) Redis에 연결하지 않는다")
    void disabledByDefaultCreatesNoRedisBeans() {
        runner.withPropertyValues("restless.ticketing.queue.redis.url=redis://127.0.0.1:1")
                .run(context -> assertThat(context).hasNotFailed()
                        .doesNotHaveBean(RedisClient.class).doesNotHaveBean(StatefulRedisConnection.class));
        runner.withPropertyValues("restless.ticketing.queue.enabled=false")
                .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(RedisClient.class));
    }

    @Test
    @DisplayName("대기열을 켜면 설정한 Redis에 기동 때 연결한다")
    void enabledConnectsToConfiguredRedis() {
        runner.withPropertyValues("restless.ticketing.queue.enabled=true",
                        "restless.ticketing.queue.redis.url=" + TicketQueueRedisContainer.url())
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    @SuppressWarnings("unchecked")
                    StatefulRedisConnection<String, String> connection = context.getBean(StatefulRedisConnection.class);
                    assertThat(connection.sync().ping()).isEqualTo("PONG");
                });
    }

    @Test
    @DisplayName("대기열을 켰는데 주소가 비었거나 연결할 수 없으면 기동이 실패한다")
    void enabledWithoutReachableRedisFailsStartup() {
        runner.withPropertyValues("restless.ticketing.queue.enabled=true")
                .run(context -> assertThat(context).hasFailed().getFailure()
                        .hasRootCauseMessage("restless.ticketing.queue.redis.url is required when the ticketing queue is enabled"));
        runner.withPropertyValues("restless.ticketing.queue.enabled=true", "restless.ticketing.queue.redis.url=redis://127.0.0.1:1")
                .run(context -> assertThat(context).hasFailed());
    }
}
