package com.restless.ticketing.infrastructure;

import io.lettuce.core.RedisNoScriptException;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * 티켓팅 대기열의 Redis 상태 (ADR-0010 Q2). 진입과 입장권 발급만 Redis를 부른다. 순번 조회는 부르지 않는다.
 *
 * <p>키(회차 p, 사용자 u). {@code {p}} 해시 태그로 한 회차의 키를 한 슬롯에 둔다.
 * <ul>
 *   <li>{@code ticketing:queue:{p}:next} 마지막 발급 번호(INCR)</li>
 *   <li>{@code ticketing:queue:{p}:base} 입장 번호 기준점(n: 기준 번호, t: 기준 시각 ms). 없으면 (B, 예매 오픈 시각)이라 오픈 순간 앞의 B명은 바로 들어간다</li>
 *   <li>{@code ticketing:queue:{p}:user:u} 사용자의 아직 차례가 안 온 번호(정렬 집합, 점수 = 번호)</li>
 *   <li>{@code ticketing:queue:{p}:pass:u} 입장권 발급 기록(n: 입장권을 준 번호, e: 만료 시각 ms)</li>
 * </ul>
 * 시각은 앱 서버 시계(ms)를 인자로 받는다. 서버끼리 몇 초 차이는 순번 몇 명 차이로 본다(ADR-0010).
 */
@Component
@ConditionalOnProperty(name = "restless.ticketing.queue.enabled", havingValue = "true")
public class TicketQueueRedisStore {

    /** 진입. 유효한 입장권이 있으면 그대로 돌려주고, 아니면 새 번호를 준다. 차례가 이미 왔으면 입장권까지 준다. */
    static final String ENTER = """
            local now = tonumber(ARGV[1])
            local pn = redis.call('HGET', KEYS[4], 'n')
            if pn then
              local pe = tonumber(redis.call('HGET', KEYS[4], 'e'))
              if pe > now then return {2, tonumber(pn), 0, pe} end
            end
            local bn = redis.call('HGET', KEYS[2], 'n')
            local bt
            if bn then bn = tonumber(bn); bt = tonumber(redis.call('HGET', KEYS[2], 't'))
            else bn = tonumber(ARGV[4]); bt = tonumber(ARGV[2]) end
            local elapsed = now - bt
            if elapsed < 0 then elapsed = 0 end
            local line = bn + math.floor(tonumber(ARGV[3]) * elapsed / 1000)
            local last = tonumber(redis.call('GET', KEYS[1]) or '0')
            local cap = last + tonumber(ARGV[4])
            if line > cap then
              line = cap
              redis.call('HSET', KEYS[2], 'n', line, 't', now)
            end
            redis.call('PEXPIRE', KEYS[2], ARGV[7])
            redis.call('ZREMRANGEBYSCORE', KEYS[3], '-inf', line)
            if redis.call('ZCARD', KEYS[3]) >= tonumber(ARGV[5]) then return {3, 0, line, 0} end
            local n = redis.call('INCR', KEYS[1])
            redis.call('PEXPIRE', KEYS[1], ARGV[7])
            if n <= line then
              local e = now + tonumber(ARGV[6])
              redis.call('HSET', KEYS[4], 'n', n, 'e', e)
              redis.call('PEXPIRE', KEYS[4], ARGV[7])
              return {2, n, line, e}
            end
            redis.call('ZADD', KEYS[3], n, n)
            redis.call('PEXPIRE', KEYS[3], ARGV[7])
            return {1, n, line, 0}
            """;

    /** 차례가 온 번호에 입장권을 준다. 유효한 입장권이 있으면 같은 만료 시각을, 만료 뒤 같은 번호 이하면 거절한다. */
    static final String CLAIM = """
            local now = tonumber(ARGV[1])
            local n = tonumber(ARGV[2])
            local pn = redis.call('HGET', KEYS[1], 'n')
            if pn then
              local pe = tonumber(redis.call('HGET', KEYS[1], 'e'))
              if pe > now then return {1, pe} end
              if n <= tonumber(pn) then return {0, 0} end
            end
            local e = now + tonumber(ARGV[3])
            redis.call('HSET', KEYS[1], 'n', n, 'e', e)
            redis.call('PEXPIRE', KEYS[1], ARGV[4])
            redis.call('ZREM', KEYS[2], n)
            return {1, e}
            """;

    public enum EnterKind { WAITING, ADMITTED, TOO_MANY_WAITING }

    /** ADMITTED면 passExpiresAtMs가 있다. WAITING이면 number와 line(진입 때 입장 번호)이 있다. */
    public record EnterResult(EnterKind kind, long number, long line, long passExpiresAtMs) {
    }

    /** 대기열 값. B(앞서 나가기 여유분)는 사람 수다. recordTtlMs는 키를 남겨 둘 시간이다. */
    public record Limits(int ratePerSecond, long burst, int maxLiveNumbers, long passTtlMs, long recordTtlMs) {
    }

    private final RedisCommands<String, String> redis;
    private final String enterSha;
    private final String claimSha;

    public TicketQueueRedisStore(StatefulRedisConnection<String, String> ticketQueueRedisConnection) {
        this.redis = ticketQueueRedisConnection.sync();
        this.enterSha = redis.scriptLoad(ENTER);
        this.claimSha = redis.scriptLoad(CLAIM);
    }

    public EnterResult enter(long performanceId, long userId, long nowMs, long bookingOpensAtMs, Limits limits) {
        String p = "ticketing:queue:{" + performanceId + "}:";
        List<Long> r = run(enterSha, ENTER, new String[] {p + "next", p + "base", p + "user:" + userId, p + "pass:" + userId},
                nowMs, bookingOpensAtMs, limits.ratePerSecond(), limits.burst(), limits.maxLiveNumbers(),
                limits.passTtlMs(), limits.recordTtlMs());
        EnterKind kind = switch (r.get(0).intValue()) {
            case 1 -> EnterKind.WAITING;
            case 2 -> EnterKind.ADMITTED;
            case 3 -> EnterKind.TOO_MANY_WAITING;
            default -> throw new IllegalStateException("unexpected enter result " + r);
        };
        return new EnterResult(kind, r.get(1), r.get(2), r.get(3));
    }

    /** 입장권 만료 시각(ms)을 돌려준다. 같은 번호로 다시 받을 수 없으면 0이다. */
    public long claim(long performanceId, long userId, long number, long nowMs, Limits limits) {
        String p = "ticketing:queue:{" + performanceId + "}:";
        List<Long> r = run(claimSha, CLAIM, new String[] {p + "pass:" + userId, p + "user:" + userId},
                nowMs, number, limits.passTtlMs(), limits.recordTtlMs());
        return r.get(0) == 1 ? r.get(1) : 0;
    }

    private List<Long> run(String sha, String script, String[] keys, Object... args) {
        String[] values = new String[args.length];
        for (int i = 0; i < args.length; i++) values[i] = String.valueOf(args[i]);
        try {
            return redis.evalsha(sha, ScriptOutputType.MULTI, keys, values);
        } catch (RedisNoScriptException e) {
            // Redis가 다시 시작돼 스크립트 캐시가 비었다.
            return redis.eval(script, ScriptOutputType.MULTI, keys, values);
        }
    }
}
