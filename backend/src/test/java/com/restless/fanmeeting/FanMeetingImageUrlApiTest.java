package com.restless.fanmeeting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

/** 팬미팅 대표 이미지 URL (#796). 등록과 수정, 공개 목록과 상세, 관리자 summary. */
@DisplayName("팬미팅 대표 이미지 URL")
class FanMeetingImageUrlApiTest extends FanMeetingApiSupport {

    static String body(String imageUrlJson) {
        Instant opensAt = Instant.now().plus(Duration.ofHours(1)).truncatedTo(ChronoUnit.SECONDS);
        return """
                {"title":"연말 팬미팅","entryOpensAt":"%s","firstNoticeScheduledAt":"%s",
                 "winnerLimit":300,"reserveLimit":100,"feeAmount":50000,
                 "meetingAt":"%s","opensAtPublic":true%s}
                """.formatted(opensAt, opensAt, opensAt.plus(Duration.ofDays(3)),
                imageUrlJson == null ? "" : ",\"imageUrl\":" + imageUrlJson);
    }

    ResultActions create(String bearer, String imageUrlJson) throws Exception {
        return mockMvc.perform(post("/api/organizer/fan-meetings").header(HttpHeaders.AUTHORIZATION, bearer)
                .contentType(MediaType.APPLICATION_JSON).content(body(imageUrlJson)));
    }

    Long created(String bearer, String imageUrlJson) throws Exception {
        String res = create(bearer, imageUrlJson).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return ((Number) JsonPath.read(res, "$.eventId")).longValue();
    }

    String stored(Long eventId) {
        return jdbc.queryForObject("SELECT image_url FROM fan_meeting_events WHERE event_id = ?", String.class, eventId);
    }

    @Test
    @DisplayName("등록한 이미지 URL이 공개 목록, 상세, 관리자 summary에 나온다")
    void createdImageUrlAppearsInListDetailAndSummary() throws Exception {
        Long eventId = created(token("ORGANIZER"), "\"https://cdn.example.com/fm/poster.jpg\"");
        assertThat(stored(eventId)).isEqualTo("https://cdn.example.com/fm/poster.jpg");

        mockMvc.perform(get("/api/fan-meetings/{id}", eventId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.imageUrl").value("https://cdn.example.com/fm/poster.jpg"));
        mockMvc.perform(get("/api/fan-meetings").param("size", "100"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[?(@.eventId == " + eventId + ")].imageUrl")
                        .value(contains("https://cdn.example.com/fm/poster.jpg")));
        mockMvc.perform(get("/api/admin/fan-meetings/{id}/summary", eventId)
                        .header(HttpHeaders.AUTHORIZATION, token("ADMIN")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.imageUrl").value("https://cdn.example.com/fm/poster.jpg"));
    }

    @Test
    @DisplayName("이미지를 빼거나 빈 문자열이면 null로 저장하고, 루트 상대 경로는 받는다")
    void missingBlankAndRelativeImageUrl() throws Exception {
        String organizer = token("ORGANIZER");
        Long withoutField = created(organizer, null);
        Long blank = created(organizer, "\"\"");
        Long relative = created(organizer, "\"/posters/fm.jpg\"");
        assertThat(stored(withoutField)).isNull();
        assertThat(stored(blank)).isNull();
        assertThat(stored(relative)).isEqualTo("/posters/fm.jpg");
        mockMvc.perform(get("/api/fan-meetings/{id}", blank))
                .andExpect(status().isOk()).andExpect(jsonPath("$.imageUrl").value(nullValue()));
    }

    @Test
    @DisplayName("http, //, javascript:, 501자는 400 INVALID_REQUEST이고 행사를 만들지 않는다")
    void rejectsInvalidImageUrl() throws Exception {
        String organizer = token("ORGANIZER");
        Long organizerId = userIdOf(organizer);
        String tooLong = "\"https://cdn.example.com/" + "a".repeat(501 - "https://cdn.example.com/".length()) + "\"";
        for (String invalid : new String[]{"\"http://cdn.example.com/a.jpg\"", "\"//evil.example.com/a.jpg\"",
                "\"javascript:alert(1)\"", tooLong}) {
            create(organizer, invalid)
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
                    .andExpect(jsonPath("$.details.fields.imageUrl").exists());
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fan_meeting_events WHERE organizer_id = ?",
                Integer.class, organizerId)).isZero();
    }

    @Test
    @DisplayName("오픈 전 수정은 전체 값을 받는다. 새 URL로 바꾸고, 빼면 지운다")
    void updateReplacesOrClearsImageUrl() throws Exception {
        String organizer = token("ORGANIZER");
        Long eventId = created(organizer, "\"https://cdn.example.com/old.jpg\"");

        mockMvc.perform(put("/api/organizer/fan-meetings/{id}", eventId).header(HttpHeaders.AUTHORIZATION, organizer)
                        .contentType(MediaType.APPLICATION_JSON).content(body("\"/posters/new.jpg\"")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.imageUrl").value("/posters/new.jpg"));
        assertThat(stored(eventId)).isEqualTo("/posters/new.jpg");

        mockMvc.perform(put("/api/organizer/fan-meetings/{id}", eventId).header(HttpHeaders.AUTHORIZATION, organizer)
                        .contentType(MediaType.APPLICATION_JSON).content(body("\"javascript:alert(1)\"")))
                .andExpect(status().isBadRequest());
        assertThat(stored(eventId)).isEqualTo("/posters/new.jpg");

        mockMvc.perform(put("/api/organizer/fan-meetings/{id}", eventId).header(HttpHeaders.AUTHORIZATION, organizer)
                        .contentType(MediaType.APPLICATION_JSON).content(body(null)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.imageUrl").value(nullValue()));
        assertThat(stored(eventId)).isNull();
    }
}
