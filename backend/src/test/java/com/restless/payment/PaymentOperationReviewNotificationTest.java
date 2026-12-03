package com.restless.payment;

import com.restless.member.application.MemberService;
import com.restless.notification.application.*;
import com.restless.payment.application.*;
import com.restless.payment.domain.*;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PaymentOperationReviewNotificationTest {
    final MemberService members = mock(MemberService.class);
    final NotificationWriter writer = mock(NotificationWriter.class);
    final NotificationExecutor executor = mock(NotificationExecutor.class);
    final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    PaymentOperationReviewNotificationListener listener;
    final PaymentOperationReviewRegisteredEvent event = new PaymentOperationReviewRegisteredEvent(
            42L, PayableType.TICKET, 7L, PaymentStatus.UNKNOWN, PaymentTest.NOW);

    @BeforeEach
    void setup() {
        doAnswer(invocation -> { invocation.<Runnable>getArgument(0).run(); return null; })
                .when(executor).execute(any(Runnable.class));
        listener = new PaymentOperationReviewNotificationListener(members,
                new NotificationDispatcher(executor, new NotificationMetrics(executor, meters)), writer, meters);
    }

    @Test
    void usesExistingDispatcherAndStablePerPaymentKey() {
        when(members.activeAdminIdsAfter(0L, 100)).thenReturn(List.of(2L, 3L));
        listener.onRegistered(event);
        var requests = ArgumentCaptor.forClass(NotificationRequest.class);
        verify(writer, times(2)).save(requests.capture());
        assertThat(requests.getAllValues()).extracting(NotificationRequest::userId).containsExactly(2L, 3L);
        assertThat(requests.getAllValues()).allSatisfy(request -> {
            assertThat(request.eventKey()).isEqualTo("PAYMENT_REVIEW:42");
            assertThat(request.type()).isEqualTo("PAYMENT_OPERATION_REVIEW");
            assertThat(request.targetType()).isEqualTo("PAYMENT_OPERATION_REVIEW");
            assertThat(request.targetId()).isEqualTo(42);
            assertThat(request.body()).contains("결제 #42", "TICKET #7");
            assertThat(request.collapseKey()).isNull();
        });
        verify(members).activeAdminIdsAfter(3L, 100);
    }

    @Test
    void noAdminsIsObservableAndDoesNotRetry() {
        listener.onRegistered(event);
        verifyNoInteractions(writer);
        verify(members, times(1)).activeAdminIdsAfter(0L, 100);
        assertThat(meters.get("payment.operation_review.notification.failure").tag("reason", "no_admin").counter().count())
                .isEqualTo(1);
    }

    @Test
    void recipientFailureIsIsolatedAndNotRetried() {
        when(members.activeAdminIdsAfter(0L, 100)).thenReturn(List.of(2L, 3L));
        doThrow(new IllegalStateException("save failed")).when(writer).save(argThat(n -> n.userId().equals(2L)));
        listener.onRegistered(event);
        verify(writer).save(argThat(n -> n.userId().equals(3L)));
        verify(writer, times(2)).save(any());
        assertThat(meters.get("notification.failure").tag("stage", "save").counter().count()).isEqualTo(1);
    }

    @Test
    void recipientLookupFailureIsObservableAndNotRetried() {
        when(members.activeAdminIdsAfter(0L, 100)).thenThrow(new IllegalStateException("lookup failed"));
        listener.onRegistered(event);
        verify(members, times(1)).activeAdminIdsAfter(0L, 100);
        verifyNoInteractions(writer);
        assertThat(meters.get("notification.failure").tag("stage", "save").counter().count()).isEqualTo(1);
    }

    @Test
    void fullQueueDoesNotRunRecipientQueryOrFailCaller() {
        doThrow(new RejectedExecutionException("full")).when(executor).execute(any(Runnable.class));
        listener.onRegistered(event);
        verifyNoInteractions(members, writer);
        assertThat(meters.get("notification.failure").tag("stage", "rejected").counter().count()).isEqualTo(1);
    }
}
