package com.restless.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

import com.restless.auction.application.AuctionCloseService;
import com.restless.auction.application.BidService;
import com.restless.notification.application.NotificationWriter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

class AuctionNotificationFailureTest extends NotificationTestSupport {
    @MockitoSpyBean NotificationWriter writer;
    @Autowired BidService bids;
    @Autowired AuctionCloseService closeService;
    @Autowired MeterRegistry meters;

    @AfterEach
    void resetWriter() {
        reset(writer);
    }

    @Test
    void 추월_또는_낙찰_알림_저장_실패가_입찰과_종료를_실패시키지_않고_다른_낙찰_알림은_저장한다() throws Exception {
        Long seller = user();
        Long former = user();
        Long winner = user();
        fixtures.credit(former, 100_000);
        fixtures.credit(winner, 100_000);
        double baseline = meters.counter("notification.failure", "stage", "save").count();
        Long outbidAuction = fixtures.openAuction(seller);
        bids.place(former, outbidAuction, 50_000, UUID.randomUUID().toString());
        doThrow(new IllegalStateException("simulated notification failure"))
                .when(writer).save(argThat(request -> request != null && request.type().equals("AUCTION_OUTBID")));
        var accepted = bids.place(winner, outbidAuction, 51_000, UUID.randomUUID().toString());
        assertThat(accepted.bidId()).isNotNull();
        await(() -> meters.counter("notification.failure", "stage", "save").count() > baseline);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM auction_bids WHERE auction_id=?", Integer.class, outbidAuction))
                .isEqualTo(2);
        assertThat(notificationCount(former)).isZero();

        reset(writer);
        Long closingSeller = user();
        Long closingWinner = user();
        fixtures.credit(closingWinner, 100_000);
        Long auction = fixtures.openAuction(closingSeller);
        bids.place(closingWinner, auction, 50_000, UUID.randomUUID().toString());
        double closeBaseline = meters.counter("notification.failure", "stage", "save").count();
        doThrow(new IllegalStateException("simulated winner notification failure"))
                .when(writer).save(argThat(request -> request != null && request.type().equals("AUCTION_WON")));
        jdbc.update("UPDATE auctions SET base_ends_at=DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 2 SECOND), "
                + "ends_at=DATE_SUB(UTC_TIMESTAMP(6), INTERVAL 2 SECOND) WHERE auction_id=?", auction);
        assertThat(closeService.close(auction)).isTrue();
        await(() -> notificationCount(closingSeller) == 1
                && meters.counter("notification.failure", "stage", "save").count() > closeBaseline);
        assertThat(notificationCount(closingWinner)).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM auctions WHERE auction_id=?", String.class, auction))
                .isEqualTo("CLOSED");
    }
}
