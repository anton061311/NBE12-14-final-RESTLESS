package com.restless.fanmeeting;

import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.restless.fanmeeting.application.FanMeetingApplicationService;
import java.sql.SQLException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/** DB 전환 중 한 번 빠르게 거절해도 응모를 다시 보내면 고유 키로 중복을 막는다 (#717). */
class FanMeetingApplyDbSwitchIntegrationTest extends FanMeetingApiSupport {

    @MockitoSpyBean
    FanMeetingApplicationService applications;

    @Test
    void 읽기전용_첫_시도는_503과_RetryAfter를_주고_재전송은_한_건만_저장한다() throws Exception {
        Long eventId = createEvent(true);
        open(eventId);
        String fan = token("USER");
        Long userId = userIdOf(fan);
        doThrow(new DataAccessResourceFailureException("database is read only",
                new RuntimeException(new SQLException("read only", "HY000", 1290))))
                .doCallRealMethod()
                .when(applications).applyNew(anyLong(), eq(eventId));

        apply(fan, eventId)
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("APPLICATION_BUSY"))
                .andExpect(header().string("Retry-After", "1"));
        org.assertj.core.api.Assertions.assertThat(countApplications(eventId)).isZero();

        apply(fan, eventId).andExpect(status().isCreated());
        org.assertj.core.api.Assertions.assertThat(countApplications(eventId)).isEqualTo(1);
        org.assertj.core.api.Assertions.assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM fan_meeting_applications WHERE event_id = ? AND user_id = ?",
                Integer.class, eventId, userId)).isEqualTo(1);

        // 첫 커밋의 응답을 못 받은 뒤 다시 보낸 경우와 같이, 기존 응모는 409로 확인되고 행은 하나다.
        apply(fan, eventId)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ALREADY_APPLIED"));
        org.assertj.core.api.Assertions.assertThat(countApplications(eventId)).isEqualTo(1);
    }
}
