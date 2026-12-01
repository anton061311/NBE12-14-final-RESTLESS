package com.restless.drop.application;

import com.restless.drop.acceptance.DropStock;
import com.restless.TestcontainersConfiguration;
import com.restless.drop.application.DropPaymentTestClockConfig.MutableClock;
import com.restless.common.error.BusinessException;
import com.restless.drop.application.dto.CreateDropRequest;
import com.restless.drop.application.dto.CreateDropReservationRequest;
import com.restless.payment.application.payable.*;
import com.restless.payment.domain.PaymentRefundKind;
import com.restless.notification.application.NotificationDispatcher;
import com.restless.drop.infrastructure.DropReservationRepository;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Timestamp;
import java.time.*;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import com.restless.notification.application.NotificationWriter;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doThrow;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.data.domain.PageRequest;

import static org.assertj.core.api.Assertions.*;

// This test covers payment settlement, not queue admission.
@SpringBootTest(properties = {"pg.provider=fake", "spring.docker.compose.enabled=false",
        "restless.drop.queue.required=false"})
@Import({TestcontainersConfiguration.class, DropPaymentTestClockConfig.class})
class DropPaymentLifecycleIntegrationTest {
    @Autowired JdbcTemplate jdbc;
    @Autowired DropAdminService admin;
    @Autowired DropReservationService holds;
    @Autowired DropPaymentResultHandler handler;
    // The same spies as the rollback recovery test, so both tests share one Spring context. Settlement is never stubbed here.
    @MockitoSpyBean DropReservationSettlement settlement;
    @Autowired DropReservationLifecycleService lifecycle;
    @Autowired DropReservationExpiryJob job;
    @Autowired PlatformTransactionManager tm;
    @Autowired MutableClock clock;
    @Autowired MeterRegistry meters;
    @Autowired NotificationDispatcher dispatcher;
    @Autowired DropReservationRepository reservationRepository;
    @MockitoSpyBean NotificationWriter writer;
    @Autowired ApplicationContext context;
    final Instant now = Instant.parse("2026-11-20T03:00:00Z");
    Long user, drop, variant, reservation, order;

    @BeforeEach
    void seed() {
        clock.now = now;
        var email = UUID.randomUUID() + "@d3.test";
        var timestamp = Timestamp.from(now);
        jdbc.update("INSERT INTO users (email, password_hash, nickname, role, status, created_at, updated_at) VALUES (?, 'hash', 'd3', 'USER', 'ACTIVE', ?, ?)", email, timestamp, timestamp);
        user = jdbc.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
        var name = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO venues (name, address, timezone, status, created_at) VALUES (?, '서울', 'Asia/Seoul', 'ACTIVE', ?)", name, timestamp);
        var venue = jdbc.queryForObject("SELECT id FROM venues WHERE name = ?", Long.class, name);
        jdbc.update("INSERT INTO concerts (venue_id, seller_id, title, status, created_at) VALUES (?, ?, ?, 'SCHEDULED', ?)", venue, user, name, timestamp);
        var concert = jdbc.queryForObject("SELECT id FROM concerts WHERE title = ?", Long.class, name);
        drop = admin.create(new CreateDropRequest(concert, "상품".repeat(100), "설명", "url", now.minusSeconds(60), now.plusSeconds(3600),
                List.of(new CreateDropRequest.Variant("SKU", "M", 39000L, 3)))).dropId();
        admin.publish(drop);
        variant = jdbc.queryForObject("SELECT id FROM drop_variants WHERE drop_id = ?", Long.class, drop);
        var hold = newHold();
        reservation = hold.reservationId();
        order = hold.orderId();
    }

    private com.restless.drop.application.dto.DropReservationResponse.Created newHold() {
        return holds.create(drop, user, UUID.randomUUID().toString(),
                new CreateDropReservationRequest(variant, "회원", "010", "서울")).body();
    }

    private <T> T tx(Supplier<T> action) {
        var tx = new TransactionTemplate(tm);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        return tx.execute(status -> action.get());
    }

    private PaymentAttemptContext attempt(long id) { return new PaymentAttemptContext(id, now); }
    private ApprovedPayment approval(long id, long amount) {
        return new ApprovedPayment(id, "test-order", "test-key", amount, now, clock.instant());
    }
    private RefundContext refund(long id, PaymentRefundKind kind) { return new RefundContext(id, kind); }
    private void begin(long id) { assertThat(tx(() -> handler.onApprovalStarting(reservation, attempt(id))).accepted()).isTrue(); }
    private void approve(long id) { assertThat(tx(() -> handler.onApproved(reservation, approval(id, 39000))).accepted()).isTrue(); }
    private String status() { return jdbc.queryForObject("SELECT status FROM drop_reservations WHERE id = ?", String.class, reservation); }
    private String orderStatus() { return jdbc.queryForObject("SELECT status FROM orders WHERE id = ?", String.class, order); }
    private void stock(int available, int reserved, int sold) {
        assertThat(DropStock.totals(jdbc, variant)).containsEntry("available", available)
                .containsEntry("reserved", reserved).containsEntry("sold", sold);
    }

    @Test
    void inv15EveryStaleCallbackLeavesCurrentPurchaseUntouched() {
        begin(101);
        tx(() -> { handler.onFailed(reservation, attempt(101)); return null; });
        begin(102);
        assertThat(tx(() -> handler.onApproved(reservation, approval(101, 39000))).rejected()).isTrue();
        tx(() -> {
            handler.onUnknown(reservation, attempt(101));
            handler.onFailed(reservation, attempt(101));
            handler.onRefunded(reservation, refund(101, PaymentRefundKind.COMPENSATION));
            return null;
        });
        assertThat(status()).isEqualTo("CONFIRMING");
        assertThat(orderStatus()).isEqualTo("PAYMENT_CONFIRMING");
        stock(2, 1, 0);
        approve(102);
        assertThat(status()).isEqualTo("CONFIRMED");
    }

    @Test
    void inv11LateApprovalAndDuplicateCallbacksApplyOnlyOnce() {
        begin(101);
        clock.now = now.plusSeconds(600);
        tx(() -> { handler.onUnknown(reservation, attempt(101)); return null; });
        assertThat(status()).isEqualTo("RECONCILING");
        assertThat(lifecycle.expire(reservation)).isFalse();
        approve(101);
        approve(101);
        tx(() -> { handler.onUnknown(reservation, attempt(101)); handler.onFailed(reservation, attempt(101)); return null; });
        assertThat(status()).isEqualTo("CONFIRMED");
        assertThat(orderStatus()).isEqualTo("PAID");
        stock(2, 0, 1);
    }

    @Test
    void approvalAtExactDeadlineIsRejectedEvenIfAttemptTimestampIsEarlier() {
        clock.now = now.plusSeconds(300);
        assertThat(tx(() -> handler.onApprovalStarting(reservation, attempt(101))).rejected()).isTrue();
        assertThat(status()).isEqualTo("RESERVED");
        assertThat(lifecycle.expire(reservation)).isTrue();
        assertThat(status()).isEqualTo("EXPIRED");
        stock(3, 0, 0);
    }

    @Test
    void failedAtDeadlineReleasesAndNotStartedOrDuplicateFailuresDoNothing() {
        tx(() -> { handler.onFailed(reservation, PaymentAttemptContext.notStarted(100L)); return null; });
        assertThat(status()).isEqualTo("RESERVED");
        begin(101);
        clock.now = now.plusSeconds(300);
        tx(() -> { handler.onFailed(reservation, attempt(101)); handler.onFailed(reservation, attempt(101)); return null; });
        assertThat(status()).isEqualTo("RELEASED");
        assertThat(orderStatus()).isEqualTo("CANCELLED");
        stock(3, 0, 0);
    }

    @Test
    void compensationKeepsStockUntilMatchingPgCancellationThenReleasesOnce() {
        begin(101);
        assertThat(tx(() -> handler.onApproved(reservation, approval(101, 39001))).rejected()).isTrue();
        assertThat(status()).isEqualTo("COMPENSATING");
        clock.now = now.plusSeconds(600);
        assertThat(lifecycle.expire(reservation)).isFalse();
        var before = meters.counter("drop.payment.result", "event", "refunded", "result", "anomaly").count();
        tx(() -> { handler.onRefunded(reservation, refund(101, PaymentRefundKind.CUSTOMER_REFUND)); return null; });
        assertThat(meters.counter("drop.payment.result", "event", "refunded", "result", "anomaly").count()).isEqualTo(before + 1);
        stock(2, 1, 0);
        tx(() -> {
            handler.onRefunded(reservation, refund(101, PaymentRefundKind.COMPENSATION));
            handler.onRefunded(reservation, refund(101, PaymentRefundKind.COMPENSATION));
            return null;
        });
        assertThat(status()).isEqualTo("RELEASED");
        assertThat(orderStatus()).isEqualTo("CANCELLED");
        stock(3, 0, 0);
    }

    @Test
    void refundRejectionKeepsSoldStockAndRetryRestoresWithoutClearingNewPurchaseSlot() {
        begin(101);
        approve(101);
        var newer = newHold();
        var refund = refund(101, PaymentRefundKind.CUSTOMER_REFUND);
        assertThat(tx(() -> handler.onRefundRequesting(reservation, refund)).accepted()).isTrue();
        tx(() -> { handler.onRefundRejected(reservation, refund); handler.onRefundRejected(reservation, refund); return null; });
        assertThat(orderStatus()).isEqualTo("REFUND_REVIEW");
        stock(1, 1, 1);
        assertThat(tx(() -> handler.onRefundRequesting(reservation, refund)).accepted()).isTrue();
        tx(() -> { handler.onRefunded(reservation, refund); handler.onRefunded(reservation, refund); return null; });
        assertThat(status()).isEqualTo("RESTORED");
        assertThat(orderStatus()).isEqualTo("REFUNDED");
        stock(2, 1, 0);
        assertThat(jdbc.queryForObject("SELECT active_reservation_id FROM drop_purchase_slots WHERE drop_id = ? AND user_id = ?", Long.class, drop, user)).isEqualTo(newer.reservationId());
    }

    @Test
    void callerRollbackRevertsReservationInventoryOrderSlotAndSuccessMetric() throws Exception {
        begin(101);
        tx(() -> { handler.onUnknown(reservation, attempt(101)); return null; });
        var before = meters.counter("drop.payment.result", "event", "approved", "result", "confirmed").count();
        assertThatIllegalStateException().isThrownBy(() -> tx(() -> {
            handler.onApproved(reservation, approval(101, 39000));
            return failBeforeCommit();
        }));
        assertThat(status()).isEqualTo("RECONCILING");
        assertThat(orderStatus()).isEqualTo("PAYMENT_REVIEW");
        stock(2, 1, 0);
        assertThat(meters.counter("drop.payment.result", "event", "approved", "result", "confirmed").count()).isEqualTo(before);
        drainNotifications();
        assertThat(notificationCount(user, "DROP_PAYMENT_CONFIRMED")).isZero();
        approve(101);
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(notificationCount(user, "DROP_PAYMENT_CONFIRMED")).isEqualTo(1));
    }

    @Test
    void twoExpiryWorkersReleaseOnceAndDisabledSchedulerLeavesRunnableJob() throws Exception {
        assertThat(context.getBeansOfType(DropReservationExpiryScheduler.class)).isEmpty();
        assertThat(context.getBean("dropReservationExpiryJob")).isSameAs(job);
        clock.now = now.plusSeconds(300);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var a = executor.submit(() -> lifecycle.expire(reservation));
            var b = executor.submit(() -> lifecycle.expire(reservation));
            assertThat(List.of(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS))).containsExactlyInAnyOrder(true, false);
        }
        job.runOnce();
        assertThat(status()).isEqualTo("EXPIRED");
        assertThat(orderStatus()).isEqualTo("CANCELLED");
        stock(3, 0, 0);
    }

    @Test
    void cancellationAndApprovalStartSerializeOnReservation() throws Exception {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var start = executor.submit(() -> tx(() -> handler.onApprovalStarting(reservation, attempt(101))).accepted());
            var cancel = executor.submit(() -> {
                try { lifecycle.cancel(drop, user, reservation); return true; }
                catch (BusinessException conflict) { return false; }
            });
            var approved = start.get(10, TimeUnit.SECONDS);
            assertThat(cancel.get(10, TimeUnit.SECONDS)).isEqualTo(!approved);
            if (approved) { assertThat(status()).isEqualTo("CONFIRMING"); stock(2, 1, 0); }
            else { assertThat(status()).isEqualTo("RELEASED"); stock(3, 0, 0); }
        }
    }

    @Test
    void loadUsesServerAmountAndBoundsLongNamesThenDisallowsStartedHold() {
        var loaded = tx(() -> handler.load(reservation)).orElseThrow();
        assertThat(loaded.amount()).isEqualTo(39000);
        assertThat(loaded.ownerUserId()).isEqualTo(user);
        assertThat(loaded.orderName()).hasSize(PayableSnapshot.MAX_ORDER_NAME_LENGTH);
        begin(101);
        assertThat(tx(() -> handler.load(reservation))).isEmpty();
    }

    @Test
    void 확인중_승인과_실패만_알리고_결과_알림은_중복되지_않는다() throws Exception {
        begin(201);
        tx(() -> { handler.onUnknown(reservation, attempt(201)); return null; });
        approve(201);
        approve(201);
        awaitType("DROP_PAYMENT_CONFIRMED", 1);
        assertNotification("DROP_PAYMENT_CONFIRMED", "DROP_PAYMENT_CONFIRMED:201", now, "구매가 확정됐어요");

        var failed = newHold();
        Long failedReservation = failed.reservationId();
        Long failedOrder = failed.orderId();
        beginFor(failedReservation, 202);
        tx(() -> { handler.onUnknown(failedReservation, attempt(202)); return null; });
        tx(() -> { handler.onFailed(failedReservation, attempt(202)); return null; });
        awaitType("DROP_PAYMENT_FAILED", 1);
        assertNotificationFor("DROP_PAYMENT_FAILED", "DROP_PAYMENT_FAILED:202", failedOrder, now, "다시 결제");
    }

    @Test
    void 기한이_지난_확인중_실패는_재결제_문구없이_알리고_취소된_드롭의_확인은_취소_알림만_낸다() throws Exception {
        begin(211);
        tx(() -> { handler.onUnknown(reservation, attempt(211)); return null; });
        clock.now = now.plusSeconds(300);
        tx(() -> { handler.onFailed(reservation, attempt(211)); return null; });
        awaitType("DROP_PAYMENT_FAILED", 1);
        assertNotification("DROP_PAYMENT_FAILED", "DROP_PAYMENT_FAILED:211", now.plusSeconds(300), "구매가 완료되지 않았어요");
        assertThat(notificationBody("DROP_PAYMENT_FAILED", "DROP_PAYMENT_FAILED:211", order)).doesNotContain("다시 결제");

        clock.now = now;
        var late = newHold();
        jdbc.update("UPDATE users SET role = 'ADMIN' WHERE id = ?", user);
        beginFor(late.reservationId(), 212);
        tx(() -> { handler.onUnknown(late.reservationId(), attempt(212)); return null; });
        admin.cancelAsOrganizer(user, drop);
        drainNotifications();
        assertThat(notificationCount(user, "DROP_CANCELLED")).isZero(); // 확인 중 점유는 취소 시점 수신 대상이 아니다
        assertThat(tx(() -> handler.onApproved(late.reservationId(), approval(212, 39000))).accepted()).isTrue();
        awaitType("DROP_CANCELLED", 1);
        assertThat(notificationCount(user, "DROP_PAYMENT_CONFIRMED")).isZero();
        assertNotificationFor("DROP_CANCELLED", "DROP_CANCELLED:" + late.reservationId(), late.orderId(), now,
                "판매 취소로 환불이 진행돼요");
    }

    @Test
    void 취소는_확정된_유료_구매자에게_한번만_알리고_재취소는_알림을_늘리지_않는다() throws Exception {
        begin(221);
        approve(221);
        jdbc.update("UPDATE users SET role = 'ADMIN' WHERE id = ?", user);
        assertThatIllegalStateException().isThrownBy(() -> tx(() -> {
            admin.cancelAsOrganizer(user, drop);
            return failBeforeCommit();
        }));
        drainNotifications();
        assertThat(notificationCount(user, "DROP_CANCELLED")).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM drops WHERE id = ?", String.class, drop)).isEqualTo("SCHEDULED");
        admin.cancelAsOrganizer(user, drop);
        awaitType("DROP_CANCELLED", 1);
        assertNotification("DROP_CANCELLED", "DROP_CANCELLED:" + reservation, now, "판매 취소로 환불이 진행돼요");
        assertThatThrownBy(() -> admin.cancelAsOrganizer(user, drop)).isInstanceOf(BusinessException.class);
        drainNotifications();
        assertThat(notificationCount(user, "DROP_CANCELLED")).isEqualTo(1);
        var refund = refund(221, PaymentRefundKind.CUSTOMER_REFUND);
        tx(() -> handler.onRefundRequesting(reservation, refund));
        tx(() -> { handler.onRefunded(reservation, refund); return null; });
        awaitType("DROP_REFUNDED", 1);
        assertThat(notificationBody("DROP_REFUNDED", "DROP_REFUNDED:" + reservation, order))
                .contains("판매 취소").contains("상품");
    }

    @Test
    void 손님환불과_보상환불_거절은_실제_전이에서만_알리고_환불거절_재시도는_새_키다() throws Exception {
        begin(231);
        approve(231);
        var customerRefund = refund(231, PaymentRefundKind.CUSTOMER_REFUND);
        tx(() -> handler.onRefundRequesting(reservation, customerRefund));
        assertThatIllegalStateException().isThrownBy(() -> tx(() -> {
            handler.onRefunded(reservation, customerRefund);
            return failBeforeCommit();
        }));
        assertThat(status()).isEqualTo("CONFIRMED");
        assertThat(orderStatus()).isEqualTo("REFUND_PENDING");
        drainNotifications();
        assertThat(notificationCount(user, "DROP_REFUNDED")).isZero();
        tx(() -> { handler.onRefunded(reservation, customerRefund); handler.onRefunded(reservation, customerRefund); return null; });
        awaitType("DROP_REFUNDED", 1);
        assertNotification("DROP_REFUNDED", "DROP_REFUNDED:" + reservation, now, "환불이 완료됐어요");

        var second = newHold();
        reservation = second.reservationId(); order = second.orderId();
        begin(232);
        assertThat(tx(() -> handler.onApproved(reservation, approval(232, 39001))).rejected()).isTrue();
        tx(() -> { handler.onRefunded(reservation, refund(232, PaymentRefundKind.COMPENSATION)); return null; });
        awaitType("DROP_PAYMENT_REFUNDED", 1);
        assertNotification("DROP_PAYMENT_REFUNDED", "DROP_PAYMENT_REFUNDED:" + reservation, now,
                "결제가 확정되지 않아 결제 금액이 환불됐어요");

        var third = newHold();
        reservation = third.reservationId(); order = third.orderId();
        begin(233);
        approve(233);
        var retryableRefund = refund(233, PaymentRefundKind.CUSTOMER_REFUND);
        tx(() -> handler.onRefundRequesting(reservation, retryableRefund));
        tx(() -> { handler.onRefundRejected(reservation, retryableRefund); handler.onRefundRejected(reservation, retryableRefund); return null; });
        awaitType("DROP_REFUND_REJECTED", 1);
        assertNotification("DROP_REFUND_REJECTED", "DROP_REFUND_REJECTED:" + reservation + ":" + epochMicros(now), now,
                "환불이 확정되지 않았어요");
        clock.now = now.plusSeconds(1);
        tx(() -> handler.onRefundRequesting(reservation, retryableRefund));
        tx(() -> { handler.onRefundRejected(reservation, retryableRefund); return null; });
        awaitType("DROP_REFUND_REJECTED", 2);
        assertThat(notificationEventKeys("DROP_REFUND_REJECTED", order)).hasSize(2);
    }

    @Test
    void 취소_알림_수신자_조회는_CONFIRMED만_다루고_드롭을_구분한다() {
        jdbc.update("UPDATE drop_reservations SET status = 'CONFIRMED' WHERE id = ?", reservation);
        Long concert = jdbc.queryForObject("SELECT concert_id FROM drops WHERE id = ?", Long.class, drop);
        Long secondDrop = admin.create(new CreateDropRequest(concert, "다른 드롭", "설명", "url", now.minusSeconds(60),
                now.plusSeconds(3600), List.of(new CreateDropRequest.Variant("OTHER", "M", 39000L, 1)))).dropId();
        admin.publish(secondDrop);
        Long secondVariant = jdbc.queryForObject("SELECT id FROM drop_variants WHERE drop_id = ?", Long.class, secondDrop);
        Long otherBuyer = createUser();
        var otherReservation = holds.create(secondDrop, otherBuyer, UUID.randomUUID().toString(),
                new CreateDropReservationRequest(secondVariant, "회원", "010", "서울")).body();
        jdbc.update("UPDATE drop_reservations SET status = 'CONFIRMED' WHERE id = ?", otherReservation.reservationId());
        assertThat(reservationRepository.findNotificationRecipients(drop, 0L, PageRequest.of(0, 20)))
                .extracting(com.restless.drop.infrastructure.DropNotificationRecipient::reservationId)
                .containsExactly(reservation);
        assertThat(reservationRepository.findNotificationRecipients(secondDrop, 0L, PageRequest.of(0, 20)))
                .extracting(com.restless.drop.infrastructure.DropNotificationRecipient::userId).containsExactly(otherBuyer);
        for (String status : List.of("REFUND_PENDING", "RESERVED", "CONFIRMING", "RECONCILING", "COMPENSATING", "EXPIRED", "RELEASED", "RESTORED")) {
            jdbc.update("UPDATE drop_reservations SET status = ? WHERE id = ?", status, reservation);
            assertThat(reservationRepository.findNotificationRecipients(drop, 0L, PageRequest.of(0, 20))).isEmpty();
        }
    }

    @Test
    void 즉시_승인과_환불요청과_anomaly는_알림을_만들지_않는다() throws Exception {
        begin(241);
        approve(241);
        approve(241);
        var refund = refund(241, PaymentRefundKind.CUSTOMER_REFUND);
        tx(() -> handler.onRefundRequesting(reservation, refund));
        tx(() -> { handler.onRefunded(reservation, refund(999, PaymentRefundKind.CUSTOMER_REFUND)); return null; });
        drainNotifications();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM notifications WHERE user_id = ?", Long.class, user)).isZero();
    }

    @Test
    void 확인중_확정알림_저장이_실패해도_결제와_재고_확정은_커밋된다() {
        begin(244);
        tx(() -> { handler.onUnknown(reservation, attempt(244)); return null; });
        double failuresBefore = meters.counter("notification.failure", "stage", "save").count();
        doThrow(new IllegalStateException("writer unavailable")).when(writer)
                .save(argThat(request -> request != null && request.userId().equals(user)
                        && request.type().equals("DROP_PAYMENT_CONFIRMED")));

        approve(244);

        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(meters.counter("notification.failure", "stage", "save").count()).isEqualTo(failuresBefore + 1));
        assertThat(status()).isEqualTo("CONFIRMED");
        assertThat(orderStatus()).isEqualTo("PAID");
        stock(2, 0, 1);
    }

    @Test
    void 취소_알림_저장이_실패해도_드롭취소와_결제상태는_커밋된다() {
        begin(247);
        approve(247);
        jdbc.update("UPDATE users SET role = 'ADMIN' WHERE id = ?", user);
        double failuresBefore = saveFailures();
        failNotification("DROP_CANCELLED");

        admin.cancelAsOrganizer(user, drop);

        awaitSaveFailure(failuresBefore + 1);
        assertThat(jdbc.queryForObject("SELECT status FROM drops WHERE id = ?", String.class, drop)).isEqualTo("CANCELLED");
        assertThat(orderStatus()).isEqualTo("PAID");
        assertThat(status()).isEqualTo("CONFIRMED");
    }

    @Test
    void 확인중_실패_알림_저장이_실패해도_실패결과는_커밋된다() {
        begin(248);
        tx(() -> { handler.onUnknown(reservation, attempt(248)); return null; });
        double failuresBefore = saveFailures();
        failNotification("DROP_PAYMENT_FAILED");

        tx(() -> { handler.onFailed(reservation, attempt(248)); return null; });

        awaitSaveFailure(failuresBefore + 1);
        assertThat(status()).isEqualTo("RESERVED");
        assertThat(orderStatus()).isEqualTo("PENDING_PAYMENT");
        stock(2, 1, 0);
    }

    @Test
    void 고객환불_알림_저장이_실패해도_환불과_재고복원은_커밋된다() {
        begin(249);
        approve(249);
        var refund = refund(249, PaymentRefundKind.CUSTOMER_REFUND);
        tx(() -> handler.onRefundRequesting(reservation, refund));
        double failuresBefore = saveFailures();
        failNotification("DROP_REFUNDED");

        tx(() -> { handler.onRefunded(reservation, refund); return null; });

        awaitSaveFailure(failuresBefore + 1);
        assertThat(status()).isEqualTo("RESTORED");
        assertThat(orderStatus()).isEqualTo("REFUNDED");
        stock(3, 0, 0);
    }

    @Test
    void 환불거절_알림_저장이_실패해도_운영확인_상태가_커밋된다() {
        begin(250);
        approve(250);
        var refund = refund(250, PaymentRefundKind.CUSTOMER_REFUND);
        tx(() -> handler.onRefundRequesting(reservation, refund));
        double failuresBefore = saveFailures();
        failNotification("DROP_REFUND_REJECTED");

        tx(() -> { handler.onRefundRejected(reservation, refund); return null; });

        awaitSaveFailure(failuresBefore + 1);
        assertThat(orderStatus()).isEqualTo("REFUND_REVIEW");
        assertThat(status()).isEqualTo("CONFIRMED");
        stock(2, 0, 1);
    }

    @Test
    void 보상환불_알림_저장이_실패해도_점유해제는_커밋된다() {
        begin(251);
        assertThat(tx(() -> handler.onApproved(reservation, approval(251, 39001))).rejected()).isTrue();
        double failuresBefore = saveFailures();
        failNotification("DROP_PAYMENT_REFUNDED");

        tx(() -> { handler.onRefunded(reservation, refund(251, PaymentRefundKind.COMPENSATION)); return null; });

        awaitSaveFailure(failuresBefore + 1);
        assertThat(status()).isEqualTo("RELEASED");
        assertThat(orderStatus()).isEqualTo("CANCELLED");
        stock(3, 0, 0);
    }

    @Test
    void 누락_쿼리는_취소와_복원_알림만_찾고_취소뒤_확정한_구매는_제외한다() throws Exception {
        begin(245);
        approve(245);
        jdbc.update("UPDATE users SET role = 'ADMIN' WHERE id = ?", user);
        admin.cancelAsOrganizer(user, drop);
        awaitType("DROP_CANCELLED", 1);
        assertThat(missingDropEvents()).doesNotContain("DROP_CANCELLED:" + reservation);
        jdbc.update("DELETE FROM notifications WHERE user_id = ? AND event_key = ?", user, "DROP_CANCELLED:" + reservation);
        assertThat(missingDropEvents()).contains("DROP_CANCELLED:" + reservation);

        var refund = refund(245, PaymentRefundKind.CUSTOMER_REFUND);
        tx(() -> handler.onRefundRequesting(reservation, refund));
        tx(() -> { handler.onRefunded(reservation, refund); return null; });
        awaitType("DROP_REFUNDED", 1);
        assertThat(missingDropEvents()).doesNotContain("DROP_REFUNDED:" + reservation);
        jdbc.update("DELETE FROM notifications WHERE user_id = ? AND event_key = ?", user, "DROP_REFUNDED:" + reservation);
        assertThat(missingDropEvents()).contains("DROP_REFUNDED:" + reservation);
    }

    @Test
    void 누락_쿼리는_취소_뒤_승인된_점유를_취소알림_누락으로_세지_않는다() throws Exception {
        jdbc.update("UPDATE users SET role = 'ADMIN' WHERE id = ?", user);
        begin(246);
        tx(() -> { handler.onUnknown(reservation, attempt(246)); return null; });
        admin.cancelAsOrganizer(user, drop);
        clock.now = now.plusSeconds(1);
        assertThat(tx(() -> handler.onApproved(reservation, approval(246, 39000))).accepted()).isTrue();
        awaitType("DROP_CANCELLED", 1);
        jdbc.update("DELETE FROM notifications WHERE user_id = ? AND event_key = ?", user, "DROP_CANCELLED:" + reservation);
        assertThat(missingDropEvents()).doesNotContain("DROP_CANCELLED:" + reservation);
    }

    @Test
    void 확인중_취소된_드롭의_최종실패는_재결제_문구없이_알린다() throws Exception {
        jdbc.update("UPDATE users SET role = 'ADMIN' WHERE id = ?", user);
        begin(242);
        tx(() -> { handler.onUnknown(reservation, attempt(242)); return null; });
        admin.cancelAsOrganizer(user, drop);
        drainNotifications();
        tx(() -> { handler.onFailed(reservation, attempt(242)); return null; });
        awaitType("DROP_PAYMENT_FAILED", 1);
        assertNotification("DROP_PAYMENT_FAILED", "DROP_PAYMENT_FAILED:242", now, "판매가 취소되어 구매가 완료되지 않았어요");
        assertThat(notificationBody("DROP_PAYMENT_FAILED", "DROP_PAYMENT_FAILED:242", order)).doesNotContain("다시 결제").doesNotContain("환불");
    }

    @Test
    void 즉시_실패와_점유만료와_회원취소는_알림을_만들지_않는다() throws Exception {
        begin(243);
        tx(() -> { handler.onFailed(reservation, attempt(243)); return null; });
        clock.now = now.plusSeconds(300);
        assertThat(lifecycle.expire(reservation)).isTrue();
        clock.now = now;
        var memberCancelled = newHold();
        reservation = memberCancelled.reservationId(); order = memberCancelled.orderId();
        lifecycle.cancel(drop, user, reservation);
        drainNotifications();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM notifications WHERE user_id = ?", Long.class, user)).isZero();
    }

    private void beginFor(long reservationId, long paymentId) {
        assertThat(tx(() -> handler.onApprovalStarting(reservationId, attempt(paymentId))).accepted()).isTrue();
    }

    /** 리스너의 커밋 전 단계까지 지난 뒤 실패시킨다. 커밋 전에 알림을 넘기면 롤백한 사건이 저장된다. */
    private static Object failBeforeCommit() {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void beforeCommit(boolean readOnly) {
                throw new IllegalStateException("caller failed before commit");
            }
        });
        return null;
    }

    private Long createUser() {
        var email = UUID.randomUUID() + "@d3-other.test";
        var timestamp = Timestamp.from(now);
        jdbc.update("INSERT INTO users (email, password_hash, nickname, role, status, created_at, updated_at) "
                + "VALUES (?, 'hash', 'd3-other', 'USER', 'ACTIVE', ?, ?)", email, timestamp, timestamp);
        return jdbc.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
    }

    private void awaitType(String type, int count) {
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(notificationCount(user, type)).isEqualTo(count));
    }

    private long notificationCount(Long recipient, String type) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM notifications WHERE user_id = ? AND type = ?", Long.class, recipient, type);
    }

    private String notificationBody(String type, String key, Long target) {
        return jdbc.queryForObject("SELECT body FROM notifications WHERE user_id = ? AND type = ? AND event_key = ? AND target_id = ?",
                String.class, user, type, key, target);
    }

    private List<String> notificationEventKeys(String type, Long target) {
        return jdbc.queryForList("SELECT event_key FROM notifications WHERE user_id = ? AND type = ? AND target_id = ?",
                String.class, user, type, target);
    }

    private void assertNotification(String type, String key, Instant occurredAt, String bodyPart) {
        assertNotificationFor(type, key, order, occurredAt, bodyPart);
    }

    private void assertNotificationFor(String type, String key, Long expectedOrder, Instant occurredAt, String bodyPart) {
        var row = jdbc.queryForMap("SELECT target_type, target_id, event_key, occurred_at, title, body FROM notifications "
                + "WHERE user_id = ? AND type = ? AND event_key = ?", user, type, key);
        assertThat(row.get("target_type")).isEqualTo("ORDER");
        assertThat(((Number) row.get("target_id")).longValue()).isEqualTo(expectedOrder);
        var storedAt = ((java.time.LocalDateTime) row.get("occurred_at")).toInstant(ZoneOffset.UTC);
        assertThat(Duration.between(occurredAt, storedAt).abs()).isLessThanOrEqualTo(Duration.ofNanos(1_000));
        assertThat(row.get("body").toString()).contains(bodyPart);
        String dropTitle = jdbc.queryForObject("SELECT title FROM drops WHERE id = ?", String.class, drop);
        assertThat(row.get("body").toString()).contains(dropTitle).hasSizeLessThanOrEqualTo(500);
        assertThat(row.get("title").toString()).hasSizeLessThanOrEqualTo(150);
    }

    private static long epochMicros(Instant instant) {
        Instant truncated = instant.truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        return truncated.getEpochSecond() * 1_000_000L + truncated.getNano() / 1_000L;
    }

    private double saveFailures() {
        return meters.counter("notification.failure", "stage", "save").count();
    }

    private void failNotification(String type) {
        doThrow(new IllegalStateException("writer unavailable")).when(writer)
                .save(argThat(request -> request != null && request.userId().equals(user) && request.type().equals(type)));
    }

    private void awaitSaveFailure(double expected) {
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(saveFailures()).isEqualTo(expected));
    }

    private List<String> missingDropEvents() throws Exception {
        String sql;
        try (var input = getClass().getResourceAsStream("/harness/notification-missing-events.sql")) {
            sql = new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        return jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<List<String>>) connection -> {
            try (var statement = connection.createStatement()) {
                statement.execute("SET @notification_enabled_at = UTC_TIMESTAMP(6) - INTERVAL 30 DAY");
                try (var rows = statement.executeQuery(sql)) {
                    var found = new java.util.ArrayList<String>();
                    while (rows.next()) {
                        if (rows.getString(1).startsWith("DROP_")) found.add(rows.getString(1) + ":" + rows.getString(2));
                    }
                    return found;
                }
            }
        });
    }

    private void drainNotifications() throws Exception {
        CyclicBarrier barrier = new CyclicBarrier(3);
        for (int i = 0; i < 2; i++) dispatcher.submit("drop-drain", () -> {
            try { barrier.await(10, TimeUnit.SECONDS); }
            catch (Exception e) { throw new IllegalStateException(e); }
        });
        barrier.await(10, TimeUnit.SECONDS);
    }
}
