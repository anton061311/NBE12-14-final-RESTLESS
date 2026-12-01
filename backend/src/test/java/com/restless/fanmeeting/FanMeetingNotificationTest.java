package com.restless.fanmeeting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.restless.fanmeeting.application.FanMeetingExpiryWorker;
import com.restless.payment.application.payable.ApprovalDecision;
import com.restless.payment.application.payable.ApprovedPayment;
import com.restless.payment.application.payable.PaymentAttemptContext;
import com.restless.payment.application.payable.RefundContext;
import com.restless.payment.domain.PaymentRefundKind;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import com.restless.notification.application.NotificationDispatcher;
import com.restless.notification.application.NotificationWriter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class FanMeetingNotificationTest extends FanMeetingPromotionSupport {
    @Autowired FanMeetingExpiryWorker expiryWorker;
    @Autowired MeterRegistry meters;
    @Autowired NotificationDispatcher dispatcher;
    @MockitoSpyBean NotificationWriter writer;

    @BeforeEach
    void resetWriter() {
        reset(writer);
    }

    @AfterEach
    void resetClock() {
        reset(writer);
        clock.fixed = null;
    }

    @Test
    void 추첨_당첨_알림은_받는_사람_종류_대상_사건시각과_KST_기한을_저장한다() throws Exception {
        WinnerOrder order = winnerOrder();
        Long userId = userIdOf(order.bearer());
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(count(userId, "FANMEETING_WON")).isEqualTo(1));

        Map<String, Object> row = notification(userId, "FANMEETING_WON");
        assertThat(row.get("event_key")).isEqualTo("FANMEETING_WON:" + order.orderId());
        assertThat(row.get("target_type")).isEqualTo("FAN_MEETING");
        assertThat(((Number) row.get("target_id")).longValue()).isEqualTo(order.eventId());
        assertOccurredAt(row, issuedAt(order.orderId()));
        String deadline = DateTimeFormatter.ofPattern("M월 d일 HH:mm")
                .withZone(ZoneId.of("Asia/Seoul")).format(deadline(order.orderId()));
        assertThat(row.get("title")).isEqualTo("팬미팅에 당첨됐어요");
        assertThat(row.get("body").toString()).contains("연말 팬미팅", deadline, "결제를 완료");
        assertThat(row.get("body").toString()).hasSizeLessThanOrEqualTo(500);
        assertThat(row.get("title").toString()).hasSizeLessThanOrEqualTo(150);
    }

    @Test
    void 승격_알림은_예비_회원에게_한_번_저장한다() throws Exception {
        Long eventId = drawnEvent(1, 1, 2);
        vacate(winnerOrderIds(eventId).getFirst());
        Long promotedUser = reserveUserId(eventId, 1);
        promotionWorker.promoteDue();
        Long promotedOrder = ((Number) promotedOrders(eventId).getFirst().get("order_id")).longValue();

        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(count(promotedUser, "FANMEETING_PROMOTED")).isEqualTo(1));
        Map<String, Object> row = notification(promotedUser, "FANMEETING_PROMOTED");
        assertThat(row.get("event_key")).isEqualTo("FANMEETING_PROMOTED:" + promotedOrder);
        assertThat(row.get("target_type")).isEqualTo("FAN_MEETING");
        assertThat(((Number) row.get("target_id")).longValue()).isEqualTo(eventId);
        assertOccurredAt(row, NOON);
        assertThat(row.get("title")).isEqualTo("예비에서 당첨으로 바뀌었어요");
        assertThat(row.get("body").toString()).contains("연말 팬미팅", "13:00");
    }

    @Test
    void 무료_행사의_당첨은_결제_대신_참가_확정을_안내한다() throws Exception {
        Long eventId = closedEventWithApplicants(1, 0, 1);
        jdbc.update("UPDATE fan_meeting_events SET fee_amount = 0 WHERE event_id = ?", eventId);
        drawWorker.drawDue();
        drainNotifications();
        assertThat(jdbc.queryForObject("SELECT body FROM notifications WHERE type = 'FANMEETING_WON' "
                + "AND target_id = ?", String.class, eventId)).contains("참가를 확정").doesNotContain("결제");
    }

    @Test
    void 만료_작업은_만료_알림을_내고_결제_시도_최종_실패도_만료를_알린다() throws Exception {
        WinnerOrder workerExpired = winnerOrder();
        setDeadline(workerExpired.orderId(), Instant.now().minusSeconds(1));
        expiryWorker.expireDue();
        Long workerUser = userIdOf(workerExpired.bearer());
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(count(workerUser, "FANMEETING_EXPIRED")).isEqualTo(1));

        WinnerOrder failedExpired = winnerOrder();
        Long attempt = startApproval(failedExpired.orderId());
        setDeadline(failedExpired.orderId(), Instant.now().minusSeconds(1));
        inTx(() -> {
            handler().onFailed(failedExpired.orderId(), new PaymentAttemptContext(attempt, Instant.now()));
            return null;
        });
        Long failedUser = userIdOf(failedExpired.bearer());
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(count(failedUser, "FANMEETING_EXPIRED")).isEqualTo(1));
        assertThat(notification(failedUser, "FANMEETING_EXPIRED").get("event_key"))
                .isEqualTo("FANMEETING_EXPIRED:" + failedExpired.orderId());
    }

    @Test
    void 확인_중_승인_실패와_자동_환불을_결과에_따라_각각_한_번_알린다() throws Exception {
        WinnerOrder confirmed = winnerOrder();
        Long confirmedAttempt = startReview(confirmed.orderId());
        Instant approvedAt = Instant.now();
        inTx(() -> handler().onApproved(confirmed.orderId(), approved(confirmedAttempt, approvedAt)));
        inTx(() -> handler().onApproved(confirmed.orderId(), approved(confirmedAttempt, approvedAt)));
        Instant confirmedAt = updatedAt(confirmed.orderId());
        Long confirmedUser = userIdOf(confirmed.bearer());
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(count(confirmedUser, "FANMEETING_PAYMENT_CONFIRMED")).isEqualTo(1));
        assertResultNotification(confirmedUser, "FANMEETING_PAYMENT_CONFIRMED", confirmed,
                confirmedAt, "FANMEETING_PAYMENT_CONFIRMED:" + confirmedAttempt);

        WinnerOrder failed = winnerOrder();
        Long failedAttempt = startReview(failed.orderId());
        inTx(() -> {
            handler().onFailed(failed.orderId(), new PaymentAttemptContext(failedAttempt, Instant.now()));
            return null;
        });
        Instant failedAt = updatedAt(failed.orderId());
        inTx(() -> {
            handler().onFailed(failed.orderId(), new PaymentAttemptContext(failedAttempt, Instant.now()));
            return null;
        });
        Long failedUser = userIdOf(failed.bearer());
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(count(failedUser, "FANMEETING_PAYMENT_FAILED")).isEqualTo(1));
        assertResultNotification(failedUser, "FANMEETING_PAYMENT_FAILED", failed, failedAt,
                "FANMEETING_PAYMENT_FAILED:" + failedAttempt);

        WinnerOrder refunded = winnerOrder();
        Long refundAttempt = startApproval(refunded.orderId());
        inTx(() -> {
            ApprovalDecision decision = handler().onApproved(refunded.orderId(), new ApprovedPayment(refundAttempt,
                    "pg-" + refundAttempt, "pk-" + refundAttempt, 49_999L, Instant.now(), Instant.now()));
            assertThat(decision.rejected()).isTrue();
            return null;
        });
        inTx(() -> {
            handler().onRefunded(refunded.orderId(), new RefundContext(refundAttempt, PaymentRefundKind.COMPENSATION));
            handler().onRefunded(refunded.orderId(), new RefundContext(refundAttempt, PaymentRefundKind.COMPENSATION));
            return null;
        });
        Long refundedUser = userIdOf(refunded.bearer());
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(count(refundedUser, "FANMEETING_REFUNDED")).isEqualTo(1));
        Instant refundedAt = updatedAt(refunded.orderId());
        assertResultNotification(refundedUser, "FANMEETING_REFUNDED", refunded, refundedAt,
                "FANMEETING_REFUNDED:" + refunded.orderId());
        drainNotifications();
        assertOnlyNotification(confirmedUser, "FANMEETING_PAYMENT_CONFIRMED");
        assertOnlyNotification(failedUser, "FANMEETING_PAYMENT_FAILED");
        assertOnlyNotification(refundedUser, "FANMEETING_REFUNDED");
        // 같은 결과를 다시 받으면 저장에서 걸러지기 전에 발행 자체가 없어야 한다.
        verify(writer, times(1)).save(argThat(r -> r != null && r.userId().equals(confirmedUser)
                && r.type().equals("FANMEETING_PAYMENT_CONFIRMED")));
        verify(writer, times(1)).save(argThat(r -> r != null && r.userId().equals(failedUser)
                && r.type().equals("FANMEETING_PAYMENT_FAILED")));
        verify(writer, times(1)).save(argThat(r -> r != null && r.userId().equals(refundedUser)
                && r.type().equals("FANMEETING_REFUNDED")));
    }

    @Test
    void 즉시_승인과_즉시_실패와_포기와_refuse와_롤백은_알리지_않는다() throws Exception {
        WinnerOrder immediate = winnerOrder();
        Long approvedAttempt = startApproval(immediate.orderId());
        inTx(() -> handler().onApproved(immediate.orderId(), approved(approvedAttempt, Instant.now())));

        WinnerOrder immediateFailure = winnerOrder();
        Long failedAttempt = startApproval(immediateFailure.orderId());
        inTx(() -> {
            handler().onFailed(immediateFailure.orderId(), new PaymentAttemptContext(failedAttempt, Instant.now()));
            return null;
        });

        WinnerOrder declined = winnerOrder();
        decline(declined.bearer(), declined.eventId(), declined.orderId());

        WinnerOrder refused = winnerOrder();
        Long rejectedAttempt = startApproval(refused.orderId());
        inTx(() -> {
            handler().onApproved(refused.orderId(), new ApprovedPayment(rejectedAttempt, "pg-" + rejectedAttempt,
                    "pk-" + rejectedAttempt, 49_999L, Instant.now(), Instant.now()));
            handler().onRefunded(refused.orderId(), new RefundContext(FAKE_PAYMENT_IDS.incrementAndGet(),
                    PaymentRefundKind.COMPENSATION));
            return null;
        });

        WinnerOrder rollback = winnerOrder();
        Long rollbackAttempt = startReview(rollback.orderId());
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> inTx(() -> {
            handler().onApproved(rollback.orderId(), approved(rollbackAttempt, Instant.now()));
            throw new IllegalStateException("rollback");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(orderStatus(rollback.orderId())).isEqualTo("PAYMENT_REVIEW");
        // 커밋 직전에 실패해도 알리지 않는다. 커밋 전에 받는 리스너라면 이미 저장을 맡긴 뒤다.
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> inTx(() -> {
            handler().onApproved(rollback.orderId(), approved(rollbackAttempt, Instant.now()));
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void beforeCommit(boolean readOnly) {
                    throw new IllegalStateException("commit failure");
                }
            });
            return null;
        })).isInstanceOf(IllegalStateException.class);
        assertThat(orderStatus(rollback.orderId())).isEqualTo("PAYMENT_REVIEW");

        // 저장은 다른 스레드가 하므로 앞선 작업이 모두 끝난 뒤에 "없음"을 확인한다.
        drainNotifications();
        for (WinnerOrder order : List.of(immediate, immediateFailure, declined, refused, rollback)) {
            assertOnlyNotification(userIdOf(order.bearer()), null);
        }
    }

    @Test
    void 누락_쿼리는_팬미팅_네_종류를_찾고_알림이_있으면_누락으로_세지_않는다() throws Exception {
        WinnerOrder won = winnerOrder();
        Long wonUser = userIdOf(won.bearer());
        Long promotedEvent = drawnEvent(1, 1, 2);
        vacate(winnerOrderIds(promotedEvent).getFirst());
        Long promotedUser = reserveUserId(promotedEvent, 1);
        promotionWorker.promoteDue();
        Long promotedOrder = ((Number) promotedOrders(promotedEvent).getFirst().get("order_id")).longValue();

        clock.fixed = null;
        WinnerOrder expired = winnerOrder();
        setDeadline(expired.orderId(), Instant.now().minusSeconds(1));
        expiryWorker.expireDue();
        Long expiredUser = userIdOf(expired.bearer());

        clock.fixed = null;
        WinnerOrder refunded = winnerOrder();
        Long refundAttempt = startApproval(refunded.orderId());
        inTx(() -> {
            handler().onApproved(refunded.orderId(), new ApprovedPayment(refundAttempt,
                    "pg-" + refundAttempt, "pk-" + refundAttempt, 49_999L, Instant.now(), Instant.now()));
            return null;
        });
        inTx(() -> {
            handler().onRefunded(refunded.orderId(), new RefundContext(refundAttempt, PaymentRefundKind.COMPENSATION));
            return null;
        });
        Long refundedUser = userIdOf(refunded.bearer());

        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            assertThat(count(wonUser, "FANMEETING_WON")).isEqualTo(1);
            assertThat(count(promotedUser, "FANMEETING_PROMOTED")).isEqualTo(1);
            assertThat(count(expiredUser, "FANMEETING_EXPIRED")).isEqualTo(1);
            assertThat(count(refundedUser, "FANMEETING_REFUNDED")).isEqualTo(1);
        });

        String[] keys = {"FANMEETING_WON:" + won.orderId(), "FANMEETING_PROMOTED:" + promotedOrder,
                "FANMEETING_EXPIRED:" + expired.orderId(), "FANMEETING_REFUNDED:" + refunded.orderId()};
        assertThat(missingKeys()).doesNotContain(keys);
        for (int i = 0; i < keys.length; i++) {
            jdbc.update("DELETE FROM notifications WHERE user_id=? AND event_key=?",
                    List.of(wonUser, promotedUser, expiredUser, refundedUser).get(i), keys[i]);
        }
        assertThat(missingKeys()).contains(keys);
    }

    @Test
    void 알림_저장_실패는_추첨_승격_만료와_결제_결과를_롤백하지_않는다() throws Exception {
        double failures = meters.counter("notification.failure", "stage", "save").count();
        doThrow(new IllegalStateException("simulated fan meeting notification save failure"))
                .when(writer).save(argThat(request -> request.type().startsWith("FANMEETING_")));

        Long eventId = closedEventWithApplicants(1, 1, 2);
        drawWorker.drawDue();
        Long winnerOrder = winnerOrderIds(eventId).getFirst();
        assertThat(orderStatus(winnerOrder)).isEqualTo("PENDING_PAYMENT");

        clock.fixed = NOON;
        vacate(winnerOrder);
        promotionWorker.promoteDue();
        Long promotedOrder = ((Number) promotedOrders(eventId).getFirst().get("order_id")).longValue();
        assertThat(orderStatus(promotedOrder)).isEqualTo("PENDING_PAYMENT");
        setDeadline(promotedOrder, NOON.minusSeconds(1));
        expiryWorker.expireDue();
        assertThat(orderStatus(promotedOrder)).isEqualTo("EXPIRED");

        clock.fixed = null;
        WinnerOrder payment = winnerOrder();
        Long attempt = startReview(payment.orderId());
        inTx(() -> handler().onApproved(payment.orderId(), approved(attempt, Instant.now())));
        assertThat(orderStatus(payment.orderId())).isEqualTo("PAID");

        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(meters.counter("notification.failure", "stage", "save").count())
                        .isGreaterThanOrEqualTo(failures + 4));
        assertThat(jdbc.queryForObject("SELECT status FROM fan_meeting_draw_runs WHERE event_id = ?",
                String.class, eventId)).isEqualTo("COMPLETED");
        assertThat(reserveStatuses(eventId)).containsExactly("EXPIRED");
        assertThat(orderStatus(promotedOrder)).isEqualTo("EXPIRED");
        assertThat(orderStatus(payment.orderId())).isEqualTo("PAID");
    }

    private Long startReview(Long orderId) {
        Long attempt = startApproval(orderId);
        Instant startedAt = Instant.now();
        inTx(() -> {
            handler().onUnknown(orderId, new PaymentAttemptContext(attempt, startedAt));
            return null;
        });
        return attempt;
    }

    private void assertResultNotification(Long userId, String type, WinnerOrder order, Instant occurredAt, String key) {
        Map<String, Object> row = notification(userId, type);
        assertThat(row.get("event_key")).isEqualTo(key);
        assertThat(row.get("target_type")).isEqualTo("FAN_MEETING");
        assertThat(((Number) row.get("target_id")).longValue()).isEqualTo(order.eventId());
        if (occurredAt != null) {
            assertOccurredAt(row, occurredAt);
        }
    }

    /** 주문 시각은 반올림, 알림 시각은 버림으로 저장돼 1마이크로초 다를 수 있다. */
    private static void assertOccurredAt(Map<String, Object> row, Instant expected) {
        assertThat(((LocalDateTime) row.get("occurred_at")).toInstant(ZoneOffset.UTC))
                .isCloseTo(expected, within(1, ChronoUnit.MICROS));
    }

    private Instant updatedAt(Long orderId) {
        return jdbc.queryForObject("SELECT updated_at FROM fan_meeting_orders WHERE order_id = ?",
                LocalDateTime.class, orderId).toInstant(ZoneOffset.UTC);
    }

    /** 알림 스레드 2개를 모두 붙잡아 앞서 맡긴 작업이 끝났음을 보장한다. */
    private void drainNotifications() throws Exception {
        CyclicBarrier barrier = new CyclicBarrier(3);
        for (int i = 0; i < 2; i++) {
            dispatcher.submit("drain", () -> {
                try {
                    barrier.await(10, TimeUnit.SECONDS);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
        }
        barrier.await(10, TimeUnit.SECONDS);
    }

    /** 당첨 알림 외에 이 종류만 있다. type이 null이면 당첨 알림뿐이다. */
    private void assertOnlyNotification(Long userId, String type) {
        List<String> types = jdbc.queryForList("SELECT type FROM notifications WHERE user_id = ?", String.class, userId);
        if (type == null) {
            assertThat(types).containsExactly("FANMEETING_WON");
        } else {
            assertThat(types).containsExactlyInAnyOrder("FANMEETING_WON", type);
        }
    }

    private int count(Long userId, String type) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM notifications WHERE user_id=? AND type=?", Integer.class,
                userId, type);
    }

    private Map<String, Object> notification(Long userId, String type) {
        return jdbc.queryForMap("SELECT * FROM notifications WHERE user_id=? AND type=?", userId, type);
    }

    /** 같은 DB를 쓰는 다른 테스트의 주문도 나오므로 "종류:주문 번호"로 돌려준다. */
    private List<String> missingKeys() throws Exception {
        String sql;
        try (var input = getClass().getResourceAsStream("/harness/notification-missing-events.sql")) {
            sql = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        return jdbc.execute((ConnectionCallback<List<String>>) connection -> {
            try (var statement = connection.createStatement()) {
                statement.execute("SET @notification_enabled_at = UTC_TIMESTAMP(6) - INTERVAL 1 DAY");
                try (ResultSet rows = statement.executeQuery(sql)) {
                    List<String> types = new ArrayList<>();
                    while (rows.next()) {
                        types.add(rows.getString(1) + ":" + rows.getString(2));
                    }
                    return types;
                }
            } catch (SQLException e) {
                throw e;
            }
        });
    }
}
