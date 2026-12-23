package com.restless.drop.application;

import com.restless.common.error.BusinessException;
import com.restless.common.error.ErrorCode;
import com.restless.drop.application.dto.CreateDropReservationRequest;
import com.restless.drop.application.dto.DropReservationResponse.*;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.RequiredArgsConstructor;
import java.util.Objects;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional(propagation = Propagation.NOT_SUPPORTED)
public class DropReservationService {
    private final DropReservationTransactions transactions;
    private final MeterRegistry meters;
    private static final Logger log = LoggerFactory.getLogger(DropReservationService.class);

    public Result create(Long dropId, Long userId, String key, CreateDropReservationRequest request) {
        return create(dropId, userId, key, () -> transactions.create(dropId, userId, key, request));
    }

    /** 성공한 점유는 위임의 횟수를 하나 쓴다. 같은 키의 재요청은 쓰지 않는다. */
    public Result createByAgent(Long dropId, Long userId, String key, Long delegationId,
            CreateDropReservationRequest request) {
        Objects.requireNonNull(delegationId);
        var result = create(dropId, userId, key,
                () -> transactions.create(dropId, userId, key, request, delegationId));
        log.info("Agent drop hold delegationId={} reservationId={} replayed={}", delegationId,
                result.body().reservationId(), result.replayed());
        return result;
    }

    private Result create(Long dropId, Long userId, String key, Supplier<Result> hold) {
        var sample = Timer.start(meters);
        // Bounded outcome tag so success and sold-out latency can be read apart (never an id).
        var outcome = "error";
        try {
            if (key == null || key.isBlank() || key.length() > 100) {
                throw new BusinessException(ErrorCode.INVALID_REQUEST);
            }
            Result result;
            try {
                result = hold.get();
            } catch (DataIntegrityViolationException conflict) {
                // The failed transaction has rolled back before looking up a concurrent UNIQUE winner.
                var existing = transactions.findExisting(dropId, userId, key);
                if (existing.isEmpty()) throw conflict;
                result = new Result(existing.get(), true);
            }
            outcome = result.replayed() ? "replayed" : "created";
            count(outcome);
            return result;
        } catch (BusinessException failure) {
            outcome = switch (failure.getErrorCode()) {
                case DROP_SOLD_OUT -> "sold_out";
                case DROP_NOT_ON_SALE -> "not_on_sale";
                case DROP_ACTIVE_PURCHASE_EXISTS -> "active_exists";
                default -> "rejected";
            };
            if (!outcome.equals("rejected")) count(outcome);
            throw failure;
        } finally {
            sample.stop(meters.timer("drop.reservation.duration", "result", outcome));
        }
    }

    public Detail get(Long dropId, Long userId, Long reservationId) {
        return transactions.get(dropId, userId, reservationId);
    }

    private void count(String result) {
        meters.counter("drop.reservation", "result", result).increment();
    }
}
