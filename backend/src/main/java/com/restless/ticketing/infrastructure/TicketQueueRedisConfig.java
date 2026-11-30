package com.restless.ticketing.infrastructure;

import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.api.StatefulRedisConnection;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 티켓팅 예매 오픈 대기열의 Redis 연결 (ADR-0010 실험).
 *
 * <p>{@code restless.ticketing.queue.enabled=true}일 때만 만든다. 꺼져 있으면 Redis에 연결하지 않고
 * 좌석 조회·선점 동작도 지금과 같다. 켜져 있으면 기동 때 연결하고, 주소가 비었거나 연결할 수 없으면 기동이 실패한다.
 * 연결 하나를 모든 요청이 같이 쓴다(Lettuce 연결은 스레드에 안전하다). 끊기면 Lettuce가 다시 연결한다.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "restless.ticketing.queue.enabled", havingValue = "true")
public class TicketQueueRedisConfig {

    @Bean(destroyMethod = "shutdown")
    RedisClient ticketQueueRedisClient(@Value("${restless.ticketing.queue.redis.url:}") String url,
                                       @Value("${restless.ticketing.queue.redis.timeout:500ms}") String timeout) {
        if (url == null || url.isBlank()) {
            throw new IllegalStateException("restless.ticketing.queue.redis.url is required when the ticketing queue is enabled");
        }
        RedisURI uri = RedisURI.create(url);
        // Lettuce 기본 명령 제한 시간은 60초다. Redis가 멈추면 요청 스레드가 그만큼 묶이므로 짧게 둔다(Q6 막는다).
        uri.setTimeout(DurationStyle.detectAndParse(timeout));
        return RedisClient.create(uri);
    }

    @Bean(destroyMethod = "close")
    StatefulRedisConnection<String, String> ticketQueueRedisConnection(RedisClient ticketQueueRedisClient) {
        return ticketQueueRedisClient.connect();
    }
}
