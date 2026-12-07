package com.restless.fanmeeting.application;

import com.restless.common.error.BusinessException;
import com.restless.common.error.ErrorCode;
import com.restless.fanmeeting.infrastructure.FanMeetingEventRepository;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 응모 오픈 시각 규칙 (#808). 30분 단위만 받고, 오픈 전·응모 중 행사끼리 같은 시각을 쓰지 않는다.
 * 응모 기간이 10분 고정이라 이 둘이면 응모 기간이 겹치지 않는다.
 *
 * <p>잠금 행을 잡은 뒤 조회하므로 호출 트랜잭션은 READ COMMITTED여야 한다. REPEATABLE READ면 잠금을 기다리기 전에
 * 만든 스냅샷으로 조회해 앞 트랜잭션이 막 커밋한 행사를 못 본다.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
public class FanMeetingOpenSlotGuard {

    private static final long SLOT_SECONDS = 1800;

    private final FanMeetingEventRepository events;
    private final boolean slotRequired;

    public FanMeetingOpenSlotGuard(FanMeetingEventRepository events,
                                   @Value("${restless.fanmeeting.open-slot.enabled:true}") boolean slotRequired) {
        this.events = events;
        this.slotRequired = slotRequired;
    }

    /** opensAt을 쓸 수 있는지 확인한다. 생성은 excludedId에 0을 넘기고, 수정은 자기 행사 ID를 넘긴다. */
    public void claim(Instant opensAt, long excludedId) {
        if (slotRequired && (opensAt.getNano() != 0 || Math.floorMod(opensAt.getEpochSecond(), SLOT_SECONDS) != 0)) {
            throw new BusinessException(ErrorCode.INVALID_FAN_MEETING_SETTINGS, "응모 오픈 시각은 30분 단위로 정해 주세요.");
        }
        events.lockOpenSlots();
        if (events.isOpenTimeTaken(opensAt, excludedId)) {
            throw new BusinessException(ErrorCode.FAN_MEETING_OPEN_TIME_TAKEN);
        }
    }
}
