package com.restless.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.restless.notification.application.NotificationRequest;
import com.restless.notification.application.NotificationWriter;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.context.ApplicationContext;
import org.springframework.test.web.servlet.MvcResult;

class NotificationApiTest extends NotificationTestSupport {
    @Autowired NotificationWriter writer;
    @Autowired ApplicationContext applicationContext;

    @Test
    void 알림함은_본인_알림만_최신순으로_페이지_조회한다() throws Exception {
        Long owner = user();
        Long other = user();
        Instant occurred = Instant.parse("2026-11-30T10:00:00Z");
        for (int i = 0; i < 3; i++) save(owner, "api:" + i, occurred);
        save(other, "other", occurred.plusSeconds(1));

        MvcResult first = mockMvc.perform(get("/api/me/notifications?page=0&size=2")
                        .header(HttpHeaders.AUTHORIZATION, bearer(owner)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.totalElements").value(3)).andReturn();
        var ids = JsonPath.<java.util.List<Number>>read(first.getResponse().getContentAsString(), "$.items[*].notificationId");
        assertThat(ids.get(0).longValue()).isGreaterThan(ids.get(1).longValue());
        mockMvc.perform(get("/api/me/notifications?page=1&size=2")
                        .header(HttpHeaders.AUTHORIZATION, bearer(owner)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(1));
        mockMvc.perform(get("/api/me/notifications/unread-count")
                        .header(HttpHeaders.AUTHORIZATION, bearer(owner)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.unreadCount").value(3));
        mockMvc.perform(get("/api/me/notifications?page=-1").header(HttpHeaders.AUTHORIZATION, bearer(owner)))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/me/notifications?size=101").header(HttpHeaders.AUTHORIZATION, bearer(owner)))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/me/notifications" )).andExpect(status().isUnauthorized());
    }

    @Test
    void 읽음은_본인_소유만_가능하고_모두_읽음은_현재_알림까지만_처리한다() throws Exception {
        Long owner = user();
        Long other = user();
        save(owner, "read:one", Instant.now());
        save(other, "read:foreign", Instant.now());
        Long ownerId = jdbc.queryForObject("SELECT MAX(notification_id) FROM notifications WHERE user_id=?", Long.class, owner);
        Long foreignId = jdbc.queryForObject("SELECT MAX(notification_id) FROM notifications WHERE user_id=?", Long.class, other);

        mockMvc.perform(post("/api/me/notifications/{id}/read", foreignId)
                        .header(HttpHeaders.AUTHORIZATION, bearer(owner)))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOTIFICATION_NOT_FOUND"));
        mockMvc.perform(post("/api/me/notifications/{id}/read", ownerId)
                        .header(HttpHeaders.AUTHORIZATION, bearer(owner)))
                .andExpect(status().isNoContent());
        mockMvc.perform(post("/api/me/notifications/{id}/read", ownerId)
                        .header(HttpHeaders.AUTHORIZATION, bearer(owner)))
                .andExpect(status().isNoContent());
        save(owner, "read:after", Instant.now());
        mockMvc.perform(post("/api/me/notifications/read-all").header(HttpHeaders.AUTHORIZATION, bearer(owner)))
                .andExpect(status().isNoContent());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM notifications WHERE user_id=? AND read_at IS NULL",
                Integer.class, owner)).isZero();
        mockMvc.perform(get("/api/me/notifications/unread-count").header(HttpHeaders.AUTHORIZATION, bearer(other)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.unreadCount").value(1));
    }

    @Test
    void 알림_type에는_도메인_추가를_막는_CHECK가_없다() {
        assertThat(applicationContext.containsBean("applicationTaskExecutor")).isTrue();
        Long owner = user();
        String key = "future:" + UUID.randomUUID();
        writer.save(new NotificationRequest(owner, "FUTURE_DOMAIN_NOTICE", "제목", "내용", "AUCTION", 1L,
                key, null, Instant.now()));
        writer.save(new NotificationRequest(owner, "OTHER", "바뀐 제목", "바뀐 내용", "AUCTION", 2L,
                key, null, Instant.now().plusSeconds(1)));
        assertThat(jdbc.queryForObject("SELECT type FROM notifications WHERE user_id=?", String.class, owner))
                .isEqualTo("FUTURE_DOMAIN_NOTICE");
        assertThat(notificationCount(owner)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT title FROM notifications WHERE user_id=?", String.class, owner))
                .isEqualTo("제목");
    }

    private void save(Long owner, String key, Instant at) {
        writer.save(new NotificationRequest(owner, "AUCTION_WON", "제목", "내용", "AUCTION", 1L,
                key, null, at));
    }
}
