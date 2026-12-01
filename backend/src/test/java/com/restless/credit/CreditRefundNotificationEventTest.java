package com.restless.credit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

import com.restless.notification.application.NotificationWriter;
import com.restless.payment.application.payable.RefundContext;
import com.restless.payment.domain.PaymentRefundKind;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

class CreditRefundNotificationEventTest extends CreditChargeTestSupport {
    @MockitoSpyBean NotificationWriter writer;
    @Autowired MeterRegistry meters;

    @AfterEach void resetWriter() { reset(writer); }

    @Test
    void 완료와_거절_확정은_결과별_구매_내역_알림을_보낸다() throws Exception {
        Long completedUser = f.user("USER");
        Long completedCharge = paidCharge(completedUser, 10_000);
        Long completedPayment = paidPaymentId(completedCharge);
        inTx(() -> handler().onRefundRequesting(completedCharge,
                new RefundContext(completedPayment, PaymentRefundKind.CUSTOMER_REFUND)));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM notifications WHERE user_id=?", Integer.class, completedUser)).isZero();
        inTx(() -> handler().onRefunded(completedCharge,
                new RefundContext(completedPayment, PaymentRefundKind.CUSTOMER_REFUND)));
        awaitNotification(completedUser);
        assertThat(jdbc.queryForObject("SELECT type FROM notifications WHERE user_id=?", String.class, completedUser))
                .isEqualTo("CREDIT_REFUNDED");
        assertThat(jdbc.queryForObject("SELECT event_key FROM notifications WHERE user_id=?", String.class, completedUser))
                .isEqualTo("REFUNDED:" + completedCharge);
        assertThat(jdbc.queryForObject("SELECT target_type FROM notifications WHERE user_id=?", String.class, completedUser))
                .isEqualTo("CREDIT_CHARGE");
        assertThat(jdbc.queryForObject("SELECT target_id FROM notifications WHERE user_id=?", Long.class, completedUser))
                .isEqualTo(completedCharge);

        Long rejectedUser = f.user("USER");
        Long rejectedCharge = paidCharge(rejectedUser, 12_000);
        Long rejectedPayment = paidPaymentId(rejectedCharge);
        inTx(() -> handler().onRefundRequesting(rejectedCharge,
                new RefundContext(rejectedPayment, PaymentRefundKind.CUSTOMER_REFUND)));
        inTx(() -> handler().onRefundRejected(rejectedCharge,
                new RefundContext(rejectedPayment, PaymentRefundKind.CUSTOMER_REFUND)));
        awaitNotification(rejectedUser);
        assertThat(jdbc.queryForObject("SELECT type FROM notifications WHERE user_id=?", String.class, rejectedUser))
                .isEqualTo("CREDIT_REFUND_REJECTED");
        assertThat(jdbc.queryForObject("SELECT event_key FROM notifications WHERE user_id=?", String.class, rejectedUser))
                .isEqualTo("REFUND_REJECTED:" + rejectedCharge + ":1");
        assertThat(chargeStatus(rejectedCharge)).isEqualTo("PAID");
    }

    @Test
    void 환불_알림_저장_실패도_환불_확정과_크레딧_상태를_되돌리지_않는다() throws Exception {
        Long user = f.user("USER");
        Long charge = paidCharge(user, 10_000);
        Long payment = paidPaymentId(charge);
        inTx(() -> handler().onRefundRequesting(charge,
                new RefundContext(payment, PaymentRefundKind.CUSTOMER_REFUND)));
        double baseline = meters.counter("notification.failure", "stage", "save").count();
        doThrow(new IllegalStateException("simulated notification failure"))
                .when(writer).save(argThat(request -> request != null && request.type().equals("CREDIT_REFUNDED")));

        inTx(() -> handler().onRefunded(charge, new RefundContext(payment, PaymentRefundKind.CUSTOMER_REFUND)));

        awaitFailure(baseline);
        assertThat(chargeStatus(charge)).isEqualTo("REFUNDED");
        assertThat(balance(user)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM notifications WHERE user_id=?", Integer.class, user)).isZero();
    }

    private void awaitNotification(Long userId) throws InterruptedException {
        long deadline = System.nanoTime() + java.time.Duration.ofSeconds(8).toNanos();
        while (System.nanoTime() < deadline) {
            if (jdbc.queryForObject("SELECT COUNT(*) FROM notifications WHERE user_id=?", Integer.class, userId) > 0) return;
            Thread.sleep(20);
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM notifications WHERE user_id=?", Integer.class, userId)).isPositive();
    }

    private void awaitFailure(double baseline) throws InterruptedException {
        long deadline = System.nanoTime() + java.time.Duration.ofSeconds(8).toNanos();
        while (System.nanoTime() < deadline) {
            if (meters.counter("notification.failure", "stage", "save").count() > baseline) return;
            Thread.sleep(20);
        }
        assertThat(meters.counter("notification.failure", "stage", "save").count()).isGreaterThan(baseline);
    }
}
