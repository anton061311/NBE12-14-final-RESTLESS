package com.restless.payment.application;

import com.restless.payment.application.pg.*;
import com.restless.payment.domain.*;
import com.restless.payment.infrastructure.PaymentRepository;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.*;
import java.util.*;
import java.util.function.Supplier;

/** Queries may overlap across servers. Only locked state transitions invoke domain callbacks. */
@Service
@EnableConfigurationProperties(PaymentReconciliationProperties.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
public class PaymentReconciler {
    private static final Logger log = LoggerFactory.getLogger(PaymentReconciler.class);
    private final PaymentRepository payments;
    private final PaymentTransactions transactions;
    private final PgClient pg;
    private final Clock clock;
    private final MeterRegistry meters;
    private final PaymentReconciliationProperties properties;
    private volatile long openOperationReviews;
    private Instant nextOperationReviewCountAt = Instant.MIN;
    private volatile UnknownStats unknown = new UnknownStats(0, null);

    public PaymentReconciler(
            PaymentRepository payments,
            PaymentTransactions transactions,
            PgClient pg,
            Clock clock,
            MeterRegistry meters,
            PaymentReconciliationProperties properties) {
        this.payments = payments;
        this.transactions = transactions;
        this.pg = pg;
        this.clock = clock;
        this.meters = meters;
        this.properties = properties;
        Gauge.builder("payment.operation_review.open.count", this, r -> r.openOperationReviews).register(meters);
        Gauge.builder("payment.unknown.count", this, r -> r.unknown.count()).register(meters);
        Gauge.builder(
                        "payment.unknown.oldest.age.seconds",
                        this,
                        PaymentReconciler::unknownOldestAgeSeconds)
                .register(meters);
    }

    private double unknownOldestAgeSeconds() {
        UnknownStats snapshot = unknown;
        return snapshot.oldest() == null
                ? 0
                : Math.max(0, Duration.between(snapshot.oldest(), clock.instant()).toSeconds());
    }

    public void runOnce() {
        Timer.Sample timer = Timer.start(meters);
        try {
            Instant now = clock.instant();
            // Materialize all groups first: a PROCESSING -> UNKNOWN change is not queried twice in
            // one run.
            var processing =
                    candidates(
                            PaymentStatus.PROCESSING, now.minus(properties.processingStaleAfter()));
            var unknowns =
                    candidates(PaymentStatus.UNKNOWN, now.minus(properties.unknownRetryAfter()));
            var ready =
                    select(
                            "ready_expired",
                            () ->
                                    payments.findByStatusAndExpiresAtBeforeOrderByExpiresAtAscIdAsc(
                                            PaymentStatus.READY,
                                            now,
                                            PageRequest.of(0, properties.batchSize())));
            var cancelling =
                    candidates(
                            PaymentStatus.CANCEL_PENDING, now.minus(properties.cancelStaleAfter()));
            var cancelUnknown =
                    candidates(
                            PaymentStatus.CANCEL_UNKNOWN,
                            now.minus(properties.unknownRetryAfter()));
            for (var p : processing) approval(p, "processing");
            for (var p : unknowns) approval(p, "unknown");
            for (var p : ready) {
                try {
                    processed(
                            "ready_expired",
                            transactions.expireReady(p.id()) ? "expired" : "skipped");
                } catch (RuntimeException error) {
                    failure("apply", p.id(), error);
                }
            }
            for (var p : cancelling) cancellation(p);
            for (var p : cancelUnknown) cancellation(p);
            refreshOperationReviewCount();
            try {
                var summary = payments.summarizeUnknown();
                unknown = new UnknownStats(summary.getCount(), summary.getOldest());
            } catch (RuntimeException error) {
                failure("monitor", null, error);
            }
        } finally {
            timer.stop(meters.timer("payment.reconcile.run"));
        }
    }

    /** One indexed aggregate per minute per instance; failed observations retain the last value. */
    private synchronized void refreshOperationReviewCount() {
        Instant now = clock.instant();
        if (now.isBefore(nextOperationReviewCountAt)) return;
        nextOperationReviewCountAt = now.plusSeconds(60);
        try {
            openOperationReviews = payments.countByOperationReviewOpenAtIsNotNull();
        } catch (RuntimeException error) {
            failure("operation_review_count", null, error);
        }
    }

    private List<Candidate> candidates(PaymentStatus status, Instant cutoff) {
        return select(
                status.name().toLowerCase(Locale.ROOT),
                () ->
                        payments.findByStatusAndUpdatedAtLessThanEqualOrderByUpdatedAtAscIdAsc(
                                status, cutoff, PageRequest.of(0, properties.batchSize())));
    }

    private List<Candidate> select(String target, Supplier<List<Payment>> query) {
        try {
            return query.get().stream()
                    .map(p -> new Candidate(p.getId(), p.getPgOrderId(), p.getStatus()))
                    .toList();
        } catch (RuntimeException error) {
            failure("select_" + target, null, error);
            return List.of();
        }
    }

    private void approval(Candidate p, String target) {
        PgQueryResult result;
        try {
            result = pg.query(p.orderId());
        } catch (RuntimeException error) {
            failure("query", p.id(), error);
            result = new PgQueryResult.Unknown("PG query failed");
        }
        try {
            var step =
                    transactions.reconcileApproval(
                            p.id(), p.status(), result, properties.notFoundFinalAfter());
            processed(target, step.status().name().toLowerCase(Locale.ROOT));
            if (step.compensation() != null) {
                // Use the persisted reason (bounded to the provider limit), including on the
                // first cancellation, so every request with this key has the same payload.
                var cancellation =
                        transactions.cancellation(step.paymentId(), PaymentStatus.CANCEL_PENDING);
                if (cancellation != null) cancel(cancellation, PaymentStatus.CANCEL_PENDING, false);
            }
        } catch (RuntimeException error) {
            failure("apply", p.id(), error);
            // The apply transaction rolled back its check time. Record it separately so this
            // payment does not stay at the head of the candidate list.
            try {
                transactions.recordApprovalCheck(p.id(), p.status());
            } catch (RuntimeException checkError) {
                failure("record_check", p.id(), checkError);
            }
        }
    }

    private void cancellation(Candidate p) {
        PaymentTransactions.Cancellation c;
        try {
            c = transactions.cancellation(p.id(), p.status());
        } catch (RuntimeException error) {
            failure("cancel_prepare", p.id(), error);
            recordCancelCheck(p.id(), p.status());
            return;
        }
        if (c == null) {
            recordCancelCheck(p.id(), p.status());
            processed("cancel", "skipped");
            return;
        }
        PgQueryResult result;
        try {
            result = pg.query(p.orderId());
        } catch (RuntimeException error) {
            failure("query", p.id(), error);
            result = new PgQueryResult.Unknown("PG query failed");
        }
        try {
            if (result instanceof PgQueryResult.Cancelled cancelled) {
                processed(
                        "cancel",
                        transactions
                                .applyCancellation(
                                        c.paymentId(),
                                        c.refundId(),
                                        p.status(),
                                        new PgCancelResult.Cancelled(
                                                cancelled.transactionKey(),
                                                cancelled.cancelledAt()))
                                .toLowerCase(Locale.ROOT));
            } else if (result instanceof PgQueryResult.Approved) {
                // Recheck under locks after query before sending the same idempotent cancellation.
                c = transactions.cancellation(p.id(), p.status());
                if (c != null) cancel(c, p.status(), true);
                else {
                    recordCancelCheck(p.id(), p.status());
                    processed("cancel", "skipped");
                }
            } else {
                recordCancelCheck(p.id(), p.status());
                processed("cancel", "unresolved");
            }
        } catch (RuntimeException error) {
            failure("cancel_apply", p.id(), error);
            recordCancelCheck(p.id(), p.status());
        }
    }

    private void cancel(PaymentTransactions.Cancellation c, PaymentStatus expected, boolean retry) {
        if (retry) {
            // No per-refund tag: an id tag creates one time series per refund. The log keeps the
            // id.
            meters.counter("payment.reconcile.cancel.retry").increment();
            log.info(
                    "Retrying PG cancellation paymentId={} refundId={}",
                    c.paymentId(),
                    c.refundId());
        }
        PgCancelResult result;
        Timer.Sample cancelTimer = Timer.start(meters);
        try {
            result = pg.cancel(c.command());
        } catch (RuntimeException error) {
            failure("cancel", c.paymentId(), error);
            result = new PgCancelResult.Unknown("PG cancellation failed", null);
        } finally {
            cancelTimer.stop(meters.timer("payment.pg.cancel", "kind", c.kind().name()));
        }
        try {
            processed(
                    "cancel",
                    transactions
                            .applyCancellation(c.paymentId(), c.refundId(), expected, result)
                            .toLowerCase(Locale.ROOT));
        } catch (RuntimeException error) {
            failure("cancel_apply", c.paymentId(), error);
            recordCancelCheck(c.paymentId(), expected);
        }
    }

    private void recordCancelCheck(Long paymentId, PaymentStatus expected) {
        // Keep cadence outside the rolled-back business transaction, without invoking callbacks.
        try {
            transactions.recordCancelCheck(paymentId, expected);
        } catch (RuntimeException error) {
            failure("record_check", paymentId, error);
        }
    }

    private void processed(String target, String result) {
        meters.counter("payment.reconcile.processed", "target", target, "result", result)
                .increment();
    }

    private void failure(String stage, Long paymentId, RuntimeException error) {
        // Payloads and exception messages can contain paymentKey or credentials.
        log.error(
                "Payment reconciliation failed stage={} paymentId={} errorType={} stack={}",
                stage,
                paymentId,
                error.getClass().getName(),
                Arrays.toString(error.getStackTrace()));
        meters.counter("payment.reconcile.failure", "stage", stage).increment();
    }

    private record Candidate(Long id, String orderId, PaymentStatus status) {}

    private record UnknownStats(long count, Instant oldest) {}
}
