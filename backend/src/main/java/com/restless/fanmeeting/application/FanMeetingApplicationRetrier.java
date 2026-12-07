package com.restless.fanmeeting.application;

import com.restless.common.error.BusinessException;
import com.restless.common.error.ErrorCode;
import com.restless.fanmeeting.domain.FanMeetingApplication;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionTimedOutException;

/**
 * 응모 실패 처리 (transactions.md 3절). 트랜잭션 밖의 별도 빈이다(1절 10번).
 *
 * <p>첫 시도는 신규 응모 빠른 경로(상태 조회 없이 INSERT)다. (event_id, user_id) 고유 키 위반이면 횟수에 넣지 않고
 * 기존 경로로 바꾼다. 그 밖에 중복 키(1062)·교착(1213)·잠금 대기 시간 초과(1205)·쿼리 시간 초과로 실패하면, 그 트랜잭션은
 * 전체 롤백된 상태다. 10~50ms 쉬고 기존 경로로 응모를 처음부터(Event 잠금·시각 확인·내 응모 재조회) 다시 한다.
 * 최대 3회, 모두 실패하면 APPLICATION_BUSY.
 * 쿼리 시간 초과를 넣은 이유: 트랜잭션 timeout(5초)이 MySQL 잠금 대기(기본 50초)보다 짧아, 잠금을 오래 기다리면 1205보다 먼저 난다.
 * 잠금을 받은 직후 다음 쿼리 전에 5초가 이미 지났으면 Spring이 TransactionTimedOutException을 던지므로 이것도 재시도한다.
 */
@Component
@RequiredArgsConstructor
public class FanMeetingApplicationRetrier {

    static final int MAX_ATTEMPTS = 3;
    static final int MIN_BACKOFF_MS = 10;
    static final int MAX_BACKOFF_MS = 50;

    private static final int DUPLICATE_KEY = 1062;
    private static final int DEADLOCK = 1213;
    private static final int LOCK_WAIT_TIMEOUT = 1205;
    /**
     * V20261111_1020 마이그레이션의 (event_id, user_id) 고유 키 이름.
     *
     * <p>상수로 둔 이유: 이 테이블에는 고유 키가 둘(이것과 uk_fan_meeting_applications_id_event_user)이라 1062 번호만으로는
     * "이미 응모함"인지 알 수 없다. MySQL 오류 문구에 들어가는 키 이름으로 구분한다.
     *
     * <p>마이그레이션에서 이 키 이름을 바꾸면 이 상수도 같이 바꿔야 한다. 안 바꾸면 결과(409 ALREADY_APPLIED)는 같지만,
     * 이미 응모한 사람의 요청이 경로 전환 대신 재시도 1회(10~50ms 대기)로 처리되어 빠른 경로의 이득이 조용히 사라진다.
     */
    static final String EVENT_USER_UNIQUE_KEY = "uk_fan_meeting_applications_event_user";

    private static final Logger log = LoggerFactory.getLogger(FanMeetingApplicationRetrier.class);

    private final FanMeetingApplicationService applicationService;
    private final FanMeetingApplicationEligibility eligibility;
    private final MeterRegistry meterRegistry;

    /**
     * 가입 시각 검사(트랜잭션 전) 뒤 응모를 시도한다.
     * 첫 시도는 신규 응모 빠른 경로({@link FanMeetingApplicationService#applyNew}, 상태 조회 없이 INSERT)다.
     * 응모 행이 이미 있어 (event_id, user_id) 고유 키 위반이면 재시도가 아니라 경로 전환이다: 횟수에 넣지 않고,
     * 쉬지 않고 새 트랜잭션에서 {@link FanMeetingApplicationService#apply}로 판정한다(행사 잠금·시각 확인·상태 조회).
     * 그 밖의 재시도 사유는 지금처럼 횟수에 넣고 쉰 뒤 {@code apply}로 다시 한다.
     */
    public FanMeetingApplication apply(Long userId, Long eventId) {
        eligibility.check(userId, eventId);
        boolean insertFirst = true;
        for (int attempt = 1; ; attempt++) {
            try {
                return insertFirst
                        ? applicationService.applyNew(userId, eventId)
                        : applicationService.apply(userId, eventId);
            } catch (RuntimeException e) {
                if (insertFirst && isExistingApplication(e)) {
                    insertFirst = false;
                    attempt--;
                    continue;
                }
                insertFirst = false;
                Optional<String> reason = retryReason(e);
                if (reason.isEmpty()) {
                    throw e;
                }
                if (reason.get().equals("DB_READ_ONLY") || reason.get().equals("DB_CONNECTION")) {
                    throw busy(eventId, attempt, reason.get());
                }
                if (attempt >= MAX_ATTEMPTS) {
                    throw busy(eventId, attempt, reason.get());
                }
                log.info("FANMEETING_APPLY_RETRY eventId={} attempt={} reason={}", eventId, attempt, reason.get());
                pause();
            }
        }
    }

    /**
     * 503으로 끝낼 실패면 이유를, 아니면 빈 값을 준다. DB 전환 중 실패(DB_READ_ONLY, DB_CONNECTION)는 재시도하지 않고 바로
     * 503이고(#717), 그 밖의 이유(오류 번호, 시간 초과)는 재시도한다. 업무 예외(BusinessException)는 빈 값이다.
     */
    static Optional<String> retryReason(Throwable e) {
        Optional<String> switchReason = databaseSwitchReason(e);
        if (switchReason.isPresent()) {
            return switchReason;
        }
        if (e instanceof BusinessException) {
            return Optional.empty();
        }
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof TransactionTimedOutException) {
                return Optional.of("TRANSACTION_TIMEOUT");
            }
            if (t instanceof SQLTimeoutException) {
                return Optional.of("QUERY_TIMEOUT");
            }
            if (t instanceof SQLException sql) {
                int code = sql.getErrorCode();
                if (code == DUPLICATE_KEY || code == DEADLOCK || code == LOCK_WAIT_TIMEOUT) {
                    return Optional.of(String.valueOf(code));
                }
            }
        }
        return Optional.empty();
    }

    /** DB 전환 중 실패는 재시도하지 않고 바로 응답한다. */
    private static Optional<String> databaseSwitchReason(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql && sql.getErrorCode() == 1290) {
                return Optional.of("DB_READ_ONLY");
            }
        }
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql) {
                String state = sql.getSQLState();
                if (state != null && state.startsWith("08")) {
                    return Optional.of("DB_CONNECTION");
                }
            }
        }
        return Optional.empty();
    }

    private BusinessException busy(Long eventId, int attempts, String reason) {
        log.warn("FANMEETING_APPLY_BUSY eventId={} attempts={} reason={}", eventId, attempts, reason);
        meterRegistry.counter("fanmeeting.apply.busy", "reason", reason).increment();
        return new BusinessException(ErrorCode.APPLICATION_BUSY);
    }

    /** 응모 행이 이미 있어 난 고유 키 위반인지: 1062이고 (event_id, user_id) 고유 키 이름이 오류 문구에 있다. */
    static boolean isExistingApplication(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql && sql.getErrorCode() == DUPLICATE_KEY) {
                String message = sql.getMessage();
                return message != null && message.contains(EVENT_USER_UNIQUE_KEY);
            }
        }
        return false;
    }

    private static void pause() {
        try {
            Thread.sleep(ThreadLocalRandom.current().nextInt(MIN_BACKOFF_MS, MAX_BACKOFF_MS + 1));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BusinessException(ErrorCode.APPLICATION_BUSY);
        }
    }
}
