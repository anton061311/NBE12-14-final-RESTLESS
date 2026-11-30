package com.restless.drop.application;

import com.restless.drop.domain.Drop;
import com.restless.drop.infrastructure.DropQueueEntryRepository;
import com.restless.drop.infrastructure.DropRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 서버 한 대가 기억하는 SKU별 진입 마감 표시 (#660, 2026-11-30 사용자 승인).
 *
 * <p>SKU의 {@code WAITING + 미사용 유효 ADMITTED}가 {@code available x 배수}를 넘으면 그 SKU의 새 진입을
 * 409 {@code DROP_SOLD_OUT}(현재 구매 불가)으로 거절한다. 판매 중 SKU가 모두 마감이거나 품절이면 드롭 전체를 마감으로
 * 표시해 필터가 DB 전에 거절한다. 배수 0은 끈다. 기본은 0이고 prod와 perf 프로필이 1.2로 켠다.
 *
 * <p>거절 판단은 메모리만 읽는다. 표시는 유효 시간(기본 1초)마다 요청 한 건이 DB에서 드롭의 SKU별 재고 합, 대기 수,
 * 유효 허가 수를 한 문장으로 다시 읽어 만든다. 그 사이 이 서버에서 만든 대기는 SKU별로 더해 센다. 다른 서버의 진입은
 * 다음 재확인 때 보이므로 유효 시간 동안 배수보다 조금 더 들어올 수 있다.
 *
 * <p>진입만 줄인다. 입장 허가 계산, 대기 종료, 재고 점유는 이 표시를 보지 않으므로 INV-06, INV-16, INV-17과 무관하다.
 * 허가 만료, 결제 실패, 취소로 자리가 생기면 다음 재확인에서 다시 받는다. 재확인이 실패하면 표시를 지우고 진입을 받는다.
 */
@Slf4j
@Component
public class DropEntryDemandCache {
    /** available, demand: 마지막 확인 값. local: 그 뒤 이 서버에서 만든 대기 수. */
    private record Sku(long available, long demand, AtomicLong local) {
        boolean closed(double ratio) {
            return available == 0 || demand + local.get() > ratio * available;
        }
    }

    /**
     * skus: 판매 중 드롭의 활성 SKU. checkedAt: 확인 시각. closesAt: 판매 종료 시각.
     * recheckingSince: 재확인을 맡은 요청이 시작한 시각, 없으면 null.
     */
    private record State(Map<Long, Sku> skus, Instant checkedAt, Instant closesAt, Instant recheckingSince) {
        boolean allClosed(double ratio) {
            return !skus.isEmpty() && skus.values().stream().allMatch(sku -> sku.closed(ratio));
        }
    }

    private final ConcurrentHashMap<Long, State> states = new ConcurrentHashMap<>();
    private final DropQueueEntryRepository entries;
    private final DropRepository drops;
    private final DropQueueSettings settings;
    private final Clock clock;
    private final double ratio;
    private final Duration ttl;
    private final Counter rejected;
    private final Counter rechecks;
    private final MeterRegistry registry;

    public DropEntryDemandCache(DropQueueEntryRepository entries, DropRepository drops, DropQueueSettings settings,
            Clock clock, MeterRegistry registry,
            @Value("${restless.drop.queue.entry-demand-ratio:0}") double ratio,
            @Value("${restless.drop.queue.sold-out-cache-ttl:1s}") Duration ttl) {
        if (ratio != 0 && !(ratio >= 1.0)) throw new IllegalArgumentException("entry-demand-ratio must be 0 or >= 1");
        if (ttl.isNegative()) throw new IllegalArgumentException("sold-out-cache-ttl must not be negative");
        this.entries = entries;
        this.drops = drops;
        this.settings = settings;
        this.clock = clock;
        this.ratio = ratio;
        this.ttl = ttl;
        this.registry = registry;
        this.rejected = registry.counter("drop.queue.demand.rejected");
        this.rechecks = registry.counter("drop.queue.demand.recheck");
    }

    private boolean enabled() {
        return ratio > 0 && !ttl.isZero();
    }

    /**
     * 필터가 부른다. 판매 중 SKU가 모두 마감이면 true. 유효 시간이 지난 마감 표시는 요청 한 건이 DB를 다시 읽고,
     * 그동안 나머지 요청은 이전 표시를 따른다. 마감이 아닌 표시나 표시가 없으면 DB를 읽지 않는다.
     */
    public boolean rejects(Long dropId) {
        if (!enabled()) return false;
        State state = states.get(dropId);
        if (state == null || !state.allClosed(ratio)) return false;
        Instant now = clock.instant();
        if (!now.isBefore(state.closesAt())) {
            states.remove(dropId, state);
            return false;
        }
        if (now.isBefore(state.checkedAt().plus(ttl))) return reject();
        if (state.recheckingSince() != null && now.isBefore(state.recheckingSince().plus(ttl))) return reject();
        State claimed = new State(state.skus(), state.checkedAt(), state.closesAt(), now);
        if (!states.replace(dropId, state, claimed)) return rejects(dropId);
        State fresh = recheck(dropId);
        return fresh != null && fresh.allClosed(ratio) && reject();
    }

    /** 진입 전 메모리만 본다. 유효한 표시에서 그 SKU가 마감이면 true. */
    public boolean rejectsVariant(Long dropId, Long variantId) {
        if (!enabled() || variantId == null) return false;
        State state = states.get(dropId);
        if (state == null) return false;
        Instant now = clock.instant();
        if (!now.isBefore(state.closesAt())) return false;
        boolean current = now.isBefore(state.checkedAt().plus(ttl))
                || (state.recheckingSince() != null && now.isBefore(state.recheckingSince().plus(ttl)));
        Sku sku = state.skus().get(variantId);
        return current && sku != null && sku.closed(ratio) && reject();
    }

    /**
     * 진입 트랜잭션이 재고 확인 뒤 부른다. 표시가 없거나 유효 시간이 지났으면 DB를 다시 읽는다(다른 요청이 이미
     * 읽는 중이면 이전 표시를 쓴다). 이 SKU가 마감이면 false. {@code available}은 방금 읽은 값이다.
     */
    public boolean admits(Long dropId, Long variantId, long available) {
        if (!enabled()) return true;
        State state = current(dropId);
        if (state == null) return true;
        Sku sku = state.skus().get(variantId);
        if (sku == null) return true;
        if (sku.demand() + sku.local().get() > ratio * available) {
            rejected.increment();
            return false;
        }
        return true;
    }

    /** 이 서버가 그 SKU에 새 대기를 만들었다. 다음 재확인 전까지 수요에 더한다. */
    public void entered(Long dropId, Long variantId) {
        if (!enabled()) return;
        State state = states.get(dropId);
        if (state == null) return;
        Sku sku = state.skus().get(variantId);
        if (sku != null) sku.local().incrementAndGet();
    }

    private State current(Long dropId) {
        State state = states.get(dropId);
        Instant now = clock.instant();
        if (state != null && now.isBefore(state.closesAt()) && now.isBefore(state.checkedAt().plus(ttl))) return state;
        if (state != null && state.recheckingSince() != null && now.isBefore(state.recheckingSince().plus(ttl))
                && now.isBefore(state.closesAt())) return state;
        if (state != null) {
            State claimed = new State(state.skus(), state.checkedAt(), state.closesAt(), now);
            if (!states.replace(dropId, state, claimed)) return states.get(dropId);
        }
        return recheck(dropId);
    }

    /** DB에서 다시 읽어 표시를 바꾼다. 판매 중이 아니면 표시를 지운다. 실패하면 표시를 지우고 null. */
    private State recheck(Long dropId) {
        rechecks.increment();
        try {
            Instant now = clock.instant();
            Drop drop = drops.findById(dropId).filter(d -> d.isOnSale(now)).orElse(null);
            if (drop == null) {
                states.remove(dropId);
                return null;
            }
            Map<Long, Sku> skus = new HashMap<>();
            for (Object[] row : entries.entryDemandOfDrop(dropId, now, now.minus(settings.heartbeatTimeout()))) {
                long waiting = ((Number) row[2]).longValue();
                long admitted = ((Number) row[3]).longValue();
                skus.put(((Number) row[0]).longValue(),
                        new Sku(((Number) row[1]).longValue(), waiting + admitted, new AtomicLong()));
            }
            State fresh = new State(Map.copyOf(skus), now, drop.getClosesAt(), null);
            states.put(dropId, fresh);
            return fresh;
        } catch (RuntimeException e) {
            states.remove(dropId);
            log.warn("Entry demand recheck failed for drop {}; accepting entries on the normal path", dropId, e);
            registry.counter("drop.queue.demand.recheck.failed").increment();
            return null;
        }
    }

    private boolean reject() {
        rejected.increment();
        return true;
    }
}
