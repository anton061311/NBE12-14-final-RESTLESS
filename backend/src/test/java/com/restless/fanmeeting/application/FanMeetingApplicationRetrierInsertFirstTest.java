package com.restless.fanmeeting.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.restless.common.error.BusinessException;
import com.restless.common.error.ErrorCode;
import com.restless.fanmeeting.domain.FanMeetingApplication;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.SQLException;
import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.CannotCreateTransactionException;

/**
 * 첫 시도는 신규 응모 빠른 경로(applyNew), 실패 뒤에는 기존 경로(apply) (transactions.md 3절).
 * (event_id, user_id) 고유 키 충돌은 재시도 횟수에 넣지 않는 경로 전환이고, 교착 등은 지금처럼 횟수에 넣는다.
 * 실제 교착은 실행마다 날 수도 안 날 수도 있으므로 분기를 여기서 재현한다.
 */
@DisplayName("팬미팅 응모 재시도: 빠른 경로 실패 뒤의 분기")
class FanMeetingApplicationRetrierInsertFirstTest {

    final FanMeetingApplicationService service = mock(FanMeetingApplicationService.class);
    final FanMeetingApplicationEligibility eligibility = mock(FanMeetingApplicationEligibility.class);
    final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    final FanMeetingApplicationRetrier retrier = new FanMeetingApplicationRetrier(service, eligibility, meters);
    final FanMeetingApplication applied = FanMeetingApplication.apply(1L, 2L, Instant.parse("2026-11-28T00:00:00Z"));

    @Test
    @DisplayName("빠른 경로가 교착(1213)이면 기존 경로로 다시 해서 성공한다")
    void 빠른_경로_교착이면_기존_경로로_재시도한다() {
        when(service.applyNew(anyLong(), anyLong())).thenThrow(mysql(1213, "Deadlock found when trying to get lock"));
        when(service.apply(anyLong(), anyLong())).thenReturn(applied);

        assertThat(retrier.apply(2L, 1L)).isSameAs(applied);

        InOrder order = inOrder(service);
        order.verify(service).applyNew(2L, 1L);
        order.verify(service).apply(2L, 1L);
    }

    @Test
    @DisplayName("빠른 경로가 교착이고 기존 경로도 계속 잠금 대기면 첫 시도를 포함해 3회 뒤 APPLICATION_BUSY")
    void 빠른_경로_교착은_재시도_횟수에_들어간다() {
        when(service.applyNew(anyLong(), anyLong())).thenThrow(mysql(1213, "Deadlock found when trying to get lock"));
        when(service.apply(anyLong(), anyLong())).thenThrow(mysql(1205, "Lock wait timeout exceeded"));

        assertThatThrownBy(() -> retrier.apply(2L, 1L))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.APPLICATION_BUSY));
        verify(service, times(1)).applyNew(2L, 1L);
        verify(service, times(FanMeetingApplicationRetrier.MAX_ATTEMPTS - 1)).apply(2L, 1L);
        assertThat(meters.get("fanmeeting.apply.busy").tag("reason", "1205").counter().count()).isEqualTo(1);
    }

    @Test
    void DB_전환_중_읽기전용과_연결실패는_재시도나_대기없이_한번만_시도한다() {
        assertImmediateDatabaseBusy(new DataAccessResourceFailureException("read only",
                new RuntimeException(new SQLException("read only", "HY000", 1290))), "DB_READ_ONLY");

        resetService();
        assertImmediateDatabaseBusy(new CannotCreateTransactionException("cannot begin",
                new RuntimeException(new SQLException("connection lost", "08006", 0))), "DB_CONNECTION");
    }

    private void assertImmediateDatabaseBusy(RuntimeException failure, String reason) {
        when(service.applyNew(anyLong(), anyLong())).thenThrow(failure);

        assertThatThrownBy(() -> retrier.apply(2L, 1L))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.APPLICATION_BUSY));
        verify(service, times(1)).applyNew(2L, 1L);
        verify(service, never()).apply(2L, 1L);
        assertThat(meters.get("fanmeeting.apply.busy").tag("reason", reason).counter().count()).isEqualTo(1);
    }

    private void resetService() {
        org.mockito.Mockito.reset(service);
    }

    @Test
    @DisplayName("빠른 경로의 (event_id, user_id) 고유 키 충돌은 횟수에 넣지 않고 기존 경로로 바꾼다")
    void 고유_키_충돌은_경로_전환이고_횟수에_들어가지_않는다() {
        when(service.applyNew(anyLong(), anyLong())).thenThrow(mysql(1062,
                "Duplicate entry '1-2' for key 'fan_meeting_applications.uk_fan_meeting_applications_event_user'"));
        when(service.apply(anyLong(), anyLong())).thenThrow(mysql(1205, "Lock wait timeout exceeded"));

        assertThatThrownBy(() -> retrier.apply(2L, 1L)).isInstanceOf(BusinessException.class);
        verify(service, times(1)).applyNew(2L, 1L);
        verify(service, times(FanMeetingApplicationRetrier.MAX_ATTEMPTS)).apply(2L, 1L);
    }

    @Test
    @DisplayName("빠른 경로의 업무 예외(마감 등)는 재시도하지 않고 그대로 던진다")
    void 빠른_경로_업무_예외는_그대로_던진다() {
        when(service.applyNew(anyLong(), anyLong()))
                .thenThrow(new BusinessException(ErrorCode.APPLICATION_WINDOW_CLOSED));

        assertThatThrownBy(() -> retrier.apply(2L, 1L))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.APPLICATION_WINDOW_CLOSED));
        verify(service, never()).apply(anyLong(), anyLong());
    }

    @Test
    @DisplayName("고유 키 충돌 판정: 1062이고 (event_id, user_id) 키일 때만")
    void 고유_키_충돌_판정() {
        assertThat(FanMeetingApplicationRetrier.isExistingApplication(mysql(1062,
                "Duplicate entry '1-2' for key 'fan_meeting_applications.uk_fan_meeting_applications_event_user'")))
                .isTrue();
        assertThat(FanMeetingApplicationRetrier.isExistingApplication(mysql(1062,
                "Duplicate entry '9' for key 'fan_meeting_applications.PRIMARY'"))).isFalse();
        assertThat(FanMeetingApplicationRetrier.isExistingApplication(mysql(1213, "Deadlock"))).isFalse();
    }

    /** Spring이 감싼 형태처럼 SQLException을 원인으로 둔다. */
    static RuntimeException mysql(int errorCode, String message) {
        return new DataIntegrityViolationException("db",
                new RuntimeException(new SQLException(message, "23000", errorCode)));
    }
}
