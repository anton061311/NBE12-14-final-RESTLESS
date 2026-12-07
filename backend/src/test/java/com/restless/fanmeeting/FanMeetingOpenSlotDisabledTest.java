package com.restless.fanmeeting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;

/** 부하 측정용 스위치를 끄면 30분 단위 검사만 건너뛰고, 같은 시각 금지는 그대로다 (#808). */
@TestPropertySource(properties = "restless.fanmeeting.open-slot.enabled=false")
class FanMeetingOpenSlotDisabledTest extends FanMeetingApiSupport {

    ResultActions create(Instant opensAt) throws Exception {
        return mockMvc.perform(post("/api/organizer/fan-meetings").header(HttpHeaders.AUTHORIZATION, token("ORGANIZER"))
                .contentType(MediaType.APPLICATION_JSON).content(FanMeetingOpenSlotTest.body(opensAt, "측정")));
    }

    @Test
    void 끄면_어긋난_칸도_만들지만_같은_시각은_거절한다() throws Exception {
        Instant offSlot = nextOpenSlot().plusSeconds(7);

        create(offSlot).andExpect(status().isCreated());
        create(offSlot).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("FAN_MEETING_OPEN_TIME_TAKEN"));
    }

    @Test
    void 기본은_켬이고_perf_프로필만_끈다() {
        assertThat(property("application.yml")).isEqualTo("true");
        assertThat(property("application-perf.yml")).isEqualTo("false");
    }

    static String property(String file) {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource(file));
        return String.valueOf(yaml.getObject().get("restless.fanmeeting.open-slot.enabled"));
    }
}
