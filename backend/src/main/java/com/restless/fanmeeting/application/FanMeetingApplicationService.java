package com.restless.fanmeeting.application;

import com.restless.common.error.BusinessException;
import com.restless.common.error.ErrorCode;
import com.restless.fanmeeting.domain.FanMeetingApplication;
import com.restless.fanmeeting.domain.FanMeetingApplicationStatus;
import com.restless.fanmeeting.domain.FanMeetingEvent;
import com.restless.fanmeeting.infrastructure.FanMeetingApplicationRepository;
import com.restless.fanmeeting.infrastructure.FanMeetingApplicationRepository.ApplicationState;
import com.restless.fanmeeting.infrastructure.FanMeetingEventRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 응모, 응모 취소, 내 응모 상태 (transactions.md 3·4절).
 * 잠금 순서: Event FOR SHARE → Application. Event 행은 고치지 않는다.
 * 현재 시각은 Event 잠금을 잡은 뒤에 읽는다. 잠금을 기다리는 사이 마감 시각이 지나면 거절한다.
 */
@Service
@RequiredArgsConstructor
public class FanMeetingApplicationService {

    private final FanMeetingEventRepository events;
    private final FanMeetingApplicationRepository applications;
    private final Clock clock;

    /**
     * 신규 응모 빠른 경로: 내 응모 상태를 읽지 않고 바로 INSERT한다 (transactions.md 3절).
     * 이미 응모 행이 있으면 (event_id, user_id) 고유 키 위반(1062)으로 이 트랜잭션이 롤백된다.
     * 그때는 Retrier가 새 트랜잭션에서 {@link #apply}로 다시 판정한다(행사 잠금·시각 확인부터).
     */
    @Transactional(timeout = 5)
    public FanMeetingApplication applyNew(Long userId, Long eventId) {
        FanMeetingEvent event = lockEventForShare(eventId);
        Instant now = clock.instant();
        event.requireApplicationWindow(now);
        return applications.save(FanMeetingApplication.apply(eventId, userId, now));
    }

    /** 응모 1회 시도 = 트랜잭션 1개. 없으면 INSERT, 취소 상태면 같은 행을 다시 APPLIED로. */
    @Transactional(timeout = 5)
    public FanMeetingApplication apply(Long userId, Long eventId) {
        FanMeetingEvent event = lockEventForShare(eventId);
        Instant now = clock.instant();
        event.requireApplicationWindow(now);

        Optional<ApplicationState> state = applications.findStateByEventIdAndUserId(eventId, userId);
        if (state.isEmpty()) {
            return applications.save(FanMeetingApplication.apply(eventId, userId, now));
        }
        if (state.get().getStatus() == FanMeetingApplicationStatus.APPLIED) {
            throw new BusinessException(ErrorCode.ALREADY_APPLIED);
        }
        FanMeetingApplication application = lockApplication(state.get().getId());
        if (application.isApplied()) {
            throw new BusinessException(ErrorCode.ALREADY_APPLIED);
        }
        application.reapply(now);
        return application;
    }

    /** 응모 취소. APPLIED만 WITHDRAWN으로 바꾼다. */
    @Transactional(timeout = 5)
    public void cancel(Long userId, Long eventId) {
        FanMeetingEvent event = lockEventForShare(eventId);
        Instant now = clock.instant();
        event.requireApplicationWindow(now);

        ApplicationState state = applications.findStateByEventIdAndUserId(eventId, userId)
                .orElseThrow(() -> new BusinessException(ErrorCode.APPLICATION_NOT_ACTIVE));
        FanMeetingApplication application = lockApplication(state.getId());
        if (!application.isApplied()) {
            throw new BusinessException(ErrorCode.APPLICATION_NOT_ACTIVE);
        }
        application.withdraw(now);
    }

    /** 내 응모(잠금 없음). 응모한 적 없으면 빈 값, 행사가 없으면 FAN_MEETING_NOT_FOUND. */
    @Transactional(readOnly = true)
    public Optional<FanMeetingApplication> findMine(Long userId, Long eventId) {
        if (!events.existsById(eventId)) {
            throw new BusinessException(ErrorCode.FAN_MEETING_NOT_FOUND);
        }
        return applications.findByEventIdAndUserId(eventId, userId);
    }

    private FanMeetingEvent lockEventForShare(Long eventId) {
        return events.findByIdForShare(eventId)
                .orElseThrow(() -> new BusinessException(ErrorCode.FAN_MEETING_NOT_FOUND));
    }

    private FanMeetingApplication lockApplication(Long applicationId) {
        return applications.findByIdForUpdate(applicationId)
                .orElseThrow(() -> new IllegalStateException("응모 행이 사라졌습니다: " + applicationId));
    }
}
