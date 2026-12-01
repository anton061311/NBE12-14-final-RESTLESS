package com.restless.fanmeeting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.restless.TestcontainersConfiguration;
import com.restless.fanmeeting.application.FanMeetingApplicationService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.regex.Pattern;
import org.hibernate.resource.jdbc.spi.StatementInspector;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MvcResult;

/**
 * 신규 응모는 내 응모 상태를 먼저 읽지 않고 바로 INSERT한다 (transactions.md 3절).
 * 이미 응모 행이 있으면 (event_id, user_id) 고유 키 위반으로 롤백되고, 새 트랜잭션에서 행사부터 다시 잠근 뒤
 * 시각을 다시 읽고 기존 판정(중복 409, 취소 행 재응모)을 한다.
 */
@DisplayName("팬미팅 응모: 신규 응모는 상태 조회 없이 INSERT")
@Import({TestcontainersConfiguration.class, FanMeetingApplyInsertFirstTest.ScriptedClockConfig.class})
@TestPropertySource(properties =
        "spring.jpa.properties.hibernate.session_factory.statement_inspector="
                + "com.restless.fanmeeting.FanMeetingApplyInsertFirstTest$SqlCapture")
class FanMeetingApplyInsertFirstTest extends FanMeetingApiSupport {

    /** (event_id, user_id)로 응모 행을 읽는 SELECT. 행사 잠금 조회(fan_meeting_events)는 해당하지 않는다. */
    static final Pattern STATE_LOOKUP = Pattern.compile(
            "(?is)^\\s*select\\b.*\\bfrom\\s+fan_meeting_applications\\b.*\\bwhere\\b.*\\bevent_id\\s*=\\s*\\?.*\\buser_id\\s*=\\s*\\?.*");
    static final Pattern APPLICATION_INSERT = Pattern.compile("(?is)^\\s*insert\\s+into\\s+fan_meeting_applications\\b.*");

    @Autowired ServiceScriptedClock clock;

    @AfterEach
    void clearClock() {
        clock.script.clear();
    }

    @Test
    @DisplayName("신규 응모 한 건은 내 응모 상태 SELECT 없이 INSERT하고 201")
    void 신규_응모는_상태_조회_없이_INSERT한다() throws Exception {
        Long eventId = createEvent(true);
        open(eventId);
        String fan = token("USER");

        List<String> sql = SqlCapture.during(() -> apply(fan, eventId).andExpect(status().isCreated()));

        assertThat(sql).as("기록 확인: 응모 INSERT는 있어야 한다").anyMatch(s -> APPLICATION_INSERT.matcher(s).matches());
        assertThat(sql).noneMatch(s -> STATE_LOOKUP.matcher(s).matches());
        assertThat(countApplications(eventId)).isEqualTo(1);
    }

    @Test
    @DisplayName("이미 응모한 회원은 INSERT 충돌 뒤 새 트랜잭션에서 상태를 읽고 409 ALREADY_APPLIED")
    void 이미_응모한_회원은_충돌_뒤_상태를_읽고_ALREADY_APPLIED() throws Exception {
        Long eventId = createEvent(true);
        open(eventId);
        String fan = token("USER");
        apply(fan, eventId).andExpect(status().isCreated());

        List<String> sql = SqlCapture.during(() -> apply(fan, eventId)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ALREADY_APPLIED")));

        assertThat(sql).filteredOn(s -> APPLICATION_INSERT.matcher(s).matches()).as("빠른 경로의 INSERT 시도").hasSize(1);
        assertThat(sql).filteredOn(s -> STATE_LOOKUP.matcher(s).matches()).as("충돌 뒤 기존 경로의 상태 조회").hasSize(1);
        assertThat(countApplications(eventId)).isEqualTo(1);
    }

    @Test
    @DisplayName("같은 회원 첫 응모 3건이 동시면 성공 1건, 나머지 ALREADY_APPLIED, DB 1행")
    void 같은_회원_첫_응모_3건_동시() throws Exception {
        Long eventId = createEvent(true);
        open(eventId);
        String fan = token("USER");

        List<MvcResult> results = concurrently(3, () -> apply(fan, eventId).andReturn());

        assertThat(results).filteredOn(r -> r.getResponse().getStatus() == 201).hasSize(1);
        assertThat(results).filteredOn(r -> r.getResponse().getStatus() == 409)
                .hasSize(2)
                .allSatisfy(r -> assertThat(contentOf(r)).contains("\"ALREADY_APPLIED\""));
        assertThat(countApplications(eventId)).isEqualTo(1);
    }

    @Test
    @DisplayName("취소한 뒤 재응모하면 같은 응모 행을 다시 APPLIED로 쓴다")
    void 취소_후_재응모는_같은_행을_쓴다() throws Exception {
        Long eventId = createEvent(true);
        open(eventId);
        String fan = token("USER");
        apply(fan, eventId).andExpect(status().isCreated());
        Long firstId = applicationIdOf(eventId);
        cancel(fan, eventId).andExpect(status().isNoContent());

        apply(fan, eventId).andExpect(status().isCreated());

        assertThat(countApplications(eventId)).isEqualTo(1);
        assertThat(applicationIdOf(eventId)).isEqualTo(firstId);
        assertThat(jdbc.queryForObject("SELECT status FROM fan_meeting_applications WHERE event_id = ?",
                String.class, eventId)).isEqualTo("APPLIED");
    }

    /**
     * 첫 시도(빠른 경로)는 마감 전이라 INSERT까지 갔다가 기존 행과 충돌했다. 충돌 처리(새 트랜잭션)에서 행사를 잠근 뒤
     * 다시 읽은 시각으로 판정한다: 마감 1초 전이면 중복 409, 정각부터는 APPLICATION_WINDOW_CLOSED.
     */
    @ParameterizedTest(name = "충돌 처리 시각 = 마감 {0}초 → {1}")
    @CsvSource({"-1, ALREADY_APPLIED", "0, APPLICATION_WINDOW_CLOSED", "1, APPLICATION_WINDOW_CLOSED"})
    @DisplayName("충돌 처리 중 마감되면 다시 읽은 시각으로 판정한다")
    void 충돌_처리_중_마감_경계(long secondsFromClose, String expectedCode) throws Exception {
        Instant closesAt = Instant.now().truncatedTo(ChronoUnit.SECONDS).plus(Duration.ofMinutes(10));
        Long eventId = createEvent(true);
        setWindow(eventId, "OPEN", closesAt.minus(Duration.ofMinutes(20)), closesAt);
        String fan = token("USER");
        apply(fan, eventId).andExpect(status().isCreated());

        clock.script.add(closesAt.minusSeconds(5));                   // 빠른 경로: 마감 전 → INSERT 충돌
        clock.script.add(closesAt.plusSeconds(secondsFromClose));     // 충돌 처리: 잠근 뒤 다시 읽는 시각
        apply(fan, eventId)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(expectedCode));

        assertThat(clock.script).as("시각을 두 번(빠른 경로, 충돌 처리) 읽었다").isEmpty();
        assertThat(countApplications(eventId)).isEqualTo(1);
    }

    @ParameterizedTest(name = "신규 응모 시각 = 마감 {0}초 → {1}")
    @CsvSource({"-1, 201", "0, 409", "1, 409"})
    @DisplayName("신규 응모의 마감 경계: 마감 1초 전은 성공, 정각부터 APPLICATION_WINDOW_CLOSED")
    void 신규_응모_마감_경계(long secondsFromClose, int expectedStatus) throws Exception {
        Instant closesAt = Instant.now().truncatedTo(ChronoUnit.SECONDS).plus(Duration.ofMinutes(10));
        Long eventId = createEvent(true);
        setWindow(eventId, "OPEN", closesAt.minus(Duration.ofMinutes(20)), closesAt);
        String fan = token("USER");

        clock.script.add(closesAt.plusSeconds(secondsFromClose));
        MvcResult result = apply(fan, eventId).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(expectedStatus);
        if (expectedStatus == 409) {
            assertThat(contentOf(result)).contains("\"APPLICATION_WINDOW_CLOSED\"");
        }
        assertThat(countApplications(eventId)).isEqualTo(expectedStatus == 201 ? 1 : 0);
    }

    Long applicationIdOf(Long eventId) {
        return jdbc.queryForObject("SELECT application_id FROM fan_meeting_applications WHERE event_id = ?",
                Long.class, eventId);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class ScriptedClockConfig {
        @Bean
        @Primary
        ServiceScriptedClock fanMeetingApplyScriptedClock() {
            return new ServiceScriptedClock();
        }
    }

    /**
     * 응모 서비스({@link FanMeetingApplicationService})가 시각을 읽을 때만 정해 둔 시각을 차례로 준다.
     * 보안 필터·워커·테스트 준비 등 그 밖의 호출과 정해 둔 시각이 없을 때는 실제 시각이다.
     */
    static class ServiceScriptedClock extends Clock {
        private static final String SERVICE = FanMeetingApplicationService.class.getName();
        final Queue<Instant> script = new ConcurrentLinkedQueue<>();

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            if (!script.isEmpty() && calledFromService()) {
                Instant next = script.poll();
                if (next != null) {
                    return next;
                }
            }
            return Instant.now();
        }

        private static boolean calledFromService() {
            return StackWalker.getInstance().walk(frames -> frames.anyMatch(f -> f.getClassName().equals(SERVICE)));
        }
    }

    /** Hibernate가 보내는 SQL을 기록한다. 기록을 켠 스레드(테스트 요청 스레드)의 SQL만 모은다. */
    public static class SqlCapture implements StatementInspector {
        private static final ThreadLocal<List<String>> CAPTURED = new ThreadLocal<>();

        @Override
        public String inspect(String sql) {
            List<String> list = CAPTURED.get();
            if (list != null) {
                list.add(sql);
            }
            return sql;
        }

        interface Action {
            void run() throws Exception;
        }

        static List<String> during(Action action) throws Exception {
            List<String> list = new ArrayList<>();
            CAPTURED.set(list);
            try {
                action.run();
            } finally {
                CAPTURED.remove();
            }
            return list;
        }
    }
}
