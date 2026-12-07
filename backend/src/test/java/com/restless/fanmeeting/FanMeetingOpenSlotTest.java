package com.restless.fanmeeting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.mysql.MySQLContainer;

/** 응모 오픈 시각은 30분 단위이고, 오픈 전·응모 중 행사끼리 같은 시각을 쓸 수 없다 (#808). */
class FanMeetingOpenSlotTest extends FanMeetingApiSupport {

    static final String PATH = "/api/organizer/fan-meetings";

    @Autowired DataSource dataSource;
    @Autowired MySQLContainer mysql;

    static String body(Instant opensAt, String title) {
        return """
                {"title":"%s","entryOpensAt":"%s","firstNoticeScheduledAt":"%s","winnerLimit":3,
                 "reserveLimit":1,"feeAmount":1000,"meetingAt":"%s","opensAtPublic":true}
                """.formatted(title, opensAt, opensAt, opensAt.plus(Duration.ofDays(3)));
    }

    ResultActions create(Instant opensAt) throws Exception {
        return mockMvc.perform(post(PATH).header(HttpHeaders.AUTHORIZATION, token("ORGANIZER"))
                .contentType(MediaType.APPLICATION_JSON).content(body(opensAt, "슬롯")));
    }

    ResultActions edit(Long eventId, Instant opensAt, String title) throws Exception {
        return mockMvc.perform(put(PATH + "/{id}", eventId).header(HttpHeaders.AUTHORIZATION, token("ADMIN"))
                .contentType(MediaType.APPLICATION_JSON).content(body(opensAt, title)));
    }

    Instant opensAtOf(Long eventId) {
        return jdbc.queryForObject("SELECT entry_opens_at FROM fan_meeting_events WHERE event_id = ?",
                java.time.LocalDateTime.class, eventId).toInstant(java.time.ZoneOffset.UTC);
    }

    @Test
    void 초_아래_자리가_있으면_30분_단위가_아니다() throws Exception {
        create(nextOpenSlot().plusMillis(500)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_FAN_MEETING_SETTINGS"));
    }

    @ParameterizedTest(name = "칸 {0}초 → {1}")
    @CsvSource({"-1, 400", "0, 201", "1, 400", "900, 400"})
    void 오픈_시각은_30분_단위여야_한다(long secondsFromSlot, int expected) throws Exception {
        Instant opensAt = nextOpenSlot().plusSeconds(secondsFromSlot);

        ResultActions result = create(opensAt).andExpect(status().is(expected));

        if (expected == 400) {
            result.andExpect(jsonPath("$.code").value("INVALID_FAN_MEETING_SETTINGS"));
        }
    }

    @Test
    void 같은_시각은_두_번째부터_거절하고_겹친_행사를_알려주지_않는다() throws Exception {
        Instant slot = nextOpenSlot();
        create(slot).andExpect(status().isCreated());

        MvcResult second = create(slot)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("FAN_MEETING_OPEN_TIME_TAKEN"))
                .andReturn();

        assertThat(contentOf(second)).doesNotContain("eventId").doesNotContain(slot.toString());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM fan_meeting_events WHERE entry_opens_at = ?",
                Integer.class, utc(slot))).isEqualTo(1);
    }

    @Test
    void 응모_중인_행사의_시각도_자리를_차지한다() throws Exception {
        Instant slot = nextOpenSlot();
        Long opened = createEvent(true);
        jdbc.update("UPDATE fan_meeting_events SET status = 'OPEN', entry_opens_at = ?, entry_closes_at = ? "
                + "WHERE event_id = ?", utc(slot), utc(slot.plus(Duration.ofMinutes(10))), opened);

        create(slot).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("FAN_MEETING_OPEN_TIME_TAKEN"));
    }

    @Test
    void 취소한_행사의_시각은_다시_쓸_수_있다() throws Exception {
        Instant slot = nextOpenSlot();
        Long cancelled = createEvent(true);
        jdbc.update("UPDATE fan_meeting_events SET status = 'CANCELLED', entry_opens_at = ? WHERE event_id = ?",
                utc(slot), cancelled);

        create(slot).andExpect(status().isCreated());
    }

    @Test
    void 수정으로_빈_칸으로_옮기면_성공하고_옛_칸은_비워진다() throws Exception {
        Long moving = createEvent(true);
        Instant oldSlot = opensAtOf(moving);
        Instant freeSlot = nextOpenSlot();

        edit(moving, freeSlot, "빈 칸으로").andExpect(status().isOk());

        assertThat(opensAtOf(moving)).isEqualTo(freeSlot);
        create(oldSlot).andExpect(status().isCreated());
    }

    @Test
    void 수정으로_다른_행사의_시각으로_옮길_수_없다() throws Exception {
        Long taken = createEvent(true);
        Long moving = createEvent(true);

        edit(moving, opensAtOf(taken), "옮기기")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("FAN_MEETING_OPEN_TIME_TAKEN"));
        edit(moving, nextOpenSlot().plusSeconds(1), "어긋난 칸")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_FAN_MEETING_SETTINGS"));
    }

    @Test
    void 열린_행사는_빈_칸이든_찬_칸이든_수정_불가가_먼저다() throws Exception {
        Long taken = createEvent(true);
        Long opened = createEvent(true);
        open(opened);

        edit(opened, opensAtOf(taken), "열린 행사")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("FAN_MEETING_NOT_EDITABLE"));
    }

    @Test
    void 오픈_시각을_그대로_두는_수정은_기존_중복이나_어긋난_칸이어도_통과한다() throws Exception {
        Instant legacy = nextOpenSlot().plusSeconds(7);
        Long first = createEvent(true);
        Long second = createEvent(true);
        jdbc.update("UPDATE fan_meeting_events SET entry_opens_at = ?, entry_closes_at = ? WHERE event_id IN (?, ?)",
                utc(legacy), utc(legacy.plus(Duration.ofMinutes(10))), first, second);

        edit(first, legacy, "제목만 바꿈").andExpect(status().isOk());
    }

    @Test
    void 동시에_같은_시각으로_만들면_하나만_성공한다() throws Exception {
        Instant slot = nextOpenSlot();
        List<String> tokens = List.of(token("ORGANIZER"), token("ORGANIZER"), token("ORGANIZER"),
                token("ORGANIZER"), token("ORGANIZER"));
        java.util.concurrent.atomic.AtomicInteger next = new java.util.concurrent.atomic.AtomicInteger();

        List<Integer> statuses = concurrently(tokens.size(), () -> mockMvc.perform(post(PATH)
                        .header(HttpHeaders.AUTHORIZATION, tokens.get(next.getAndIncrement()))
                        .contentType(MediaType.APPLICATION_JSON).content(body(slot, "동시")))
                .andReturn().getResponse().getStatus());

        assertThat(statuses).filteredOn(s -> s == 201).hasSize(1);
        assertThat(statuses).filteredOn(s -> s == 409).hasSize(4);
    }

    /**
     * 다른 트랜잭션이 잠금 행을 쥔 채 어떤 행사를 slot으로 옮기고 있다. 요청은 잠금 행에서 기다렸다가,
     * 그 트랜잭션이 커밋한 뒤 다시 읽은 결과로 판정해야 한다. 기다리기 전에 읽은 옛 스냅샷으로 판정하면 중복이 생긴다.
     */
    @Test
    void 생성은_잠금_행을_기다린_뒤_앞_트랜잭션이_커밋한_시각을_본다() throws Exception {
        Instant slot = nextOpenSlot();
        Long other = createEvent(true);

        MvcResult result = whileHoldingLockMoving(other, slot, () -> create(slot).andReturn());

        assertThat(result.getResponse().getStatus()).isEqualTo(409);
        assertThat(contentOf(result)).contains("FAN_MEETING_OPEN_TIME_TAKEN");
    }

    @Test
    void 수정은_잠금_행을_기다린_뒤_앞_트랜잭션이_커밋한_시각을_본다() throws Exception {
        Instant slot = nextOpenSlot();
        Long other = createEvent(true);
        Long moving = createEvent(true);

        MvcResult result = whileHoldingLockMoving(other, slot, () -> edit(moving, slot, "경합").andReturn());

        assertThat(result.getResponse().getStatus()).isEqualTo(409);
        assertThat(contentOf(result)).contains("FAN_MEETING_OPEN_TIME_TAKEN");
    }

    /** 잠금 행을 잡고 other를 slot으로 옮긴 트랜잭션을 열어 둔 채 request를 보내고, request가 잠금을 기다리면 커밋한다. */
    <T> T whileHoldingLockMoving(Long other, Instant slot, Callable<T> request) throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (Connection holder = dataSource.getConnection()) {
            holder.setAutoCommit(false);
            try (Statement lock = holder.createStatement()) {
                lock.executeQuery("SELECT id FROM fan_meeting_open_slot_lock WHERE id = 1 FOR UPDATE").close();
            }
            try (PreparedStatement move = holder.prepareStatement(
                    "UPDATE fan_meeting_events SET entry_opens_at = ?, entry_closes_at = ? WHERE event_id = ?")) {
                move.setObject(1, utc(slot));
                move.setObject(2, utc(slot.plus(Duration.ofMinutes(10))));
                move.setLong(3, other);
                move.executeUpdate();
            }
            Future<T> pending = pool.submit(request);
            awaitLockWait();
            holder.commit();
            return pending.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * 요청이 오픈 시각 잠금 행을 기다리게 될 때까지(최대 10초) 본다. performance_schema는 앱 계정에 권한이 없어
     * 컨테이너 root로 관찰만 한다 (SellerAuctionLockOrderTest와 같은 방식).
     */
    void awaitLockWait() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            try (Connection root = DriverManager.getConnection(mysql.getJdbcUrl(), "root", mysql.getPassword());
                 var statement = root.createStatement();
                 var rows = statement.executeQuery("""
                         SELECT COUNT(*) FROM performance_schema.data_lock_waits w
                         JOIN performance_schema.data_locks l ON l.ENGINE_LOCK_ID = w.REQUESTING_ENGINE_LOCK_ID
                         WHERE l.OBJECT_SCHEMA = DATABASE() AND l.OBJECT_NAME = 'fan_meeting_open_slot_lock'
                         """)) {
                rows.next();
                if (rows.getInt(1) > 0) {
                    return;
                }
            }
            Thread.sleep(20);
        }
        throw new AssertionError("요청이 오픈 시각 잠금 행에서 기다리지 않았다");
    }
}
