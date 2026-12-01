package com.restless.auction.application;

import com.restless.auction.infrastructure.AuctionRepository;
import com.restless.notification.application.NotificationDispatcher;
import com.restless.notification.application.NotificationRequest;
import com.restless.notification.application.NotificationWriter;
import java.text.NumberFormat;
import java.util.Locale;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/** 경매 사건을 알림으로 저장한다 (docs/domains/notification). 요청 스레드에서는 DB를 쓰지 않는다. */
@Component
@RequiredArgsConstructor
public class AuctionNotificationListener {
    private final NotificationDispatcher dispatcher;
    private final AuctionRepository auctions;
    private final NotificationWriter notifications;

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onOutbid(BidOutbidEvent event) {
        dispatcher.submit("OUTBID:" + event.outbidBidId(), () -> {
            String title = auctionTitle(event.auctionId());
            notifications.save(new NotificationRequest(event.userId(), "AUCTION_OUTBID", "더 높은 입찰이 나왔어요",
                    title + " 경매의 현재 최고가는 " + amount(event.currentAmount()) + " 크레딧이에요.",
                    "AUCTION", event.auctionId(), "OUTBID:" + event.outbidBidId(),
                    "OUTBID:" + event.auctionId(), event.occurredAt()));
        });
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onSettled(AuctionSettledEvent event) {
        if (event.winnerUserId() == null || event.amount() == null) {
            dispatcher.submit("UNSOLD:" + event.auctionId(), () -> {
                String title = auctionTitle(event.auctionId());
                notifications.save(new NotificationRequest(event.sellerUserId(), "AUCTION_UNSOLD", "경매가 유찰됐어요",
                        title + " 경매에 낙찰자가 없어 유찰됐어요.", "AUCTION", event.auctionId(),
                        "UNSOLD:" + event.auctionId(), null, event.occurredAt()));
            });
            return;
        }

        // 낙찰자 알림과 판매자 알림은 별도 작업이라 한쪽 저장 실패가 다른 쪽을 막지 않는다.
        dispatcher.submit("WON:" + event.auctionId(), () -> {
            String title = auctionTitle(event.auctionId());
            notifications.save(new NotificationRequest(event.winnerUserId(), "AUCTION_WON", "경매에서 낙찰됐어요",
                    title + " 경매에서 " + amount(event.amount()) + " 크레딧으로 낙찰됐어요.", "AUCTION",
                    event.auctionId(), "WON:" + event.auctionId(), null, event.occurredAt()));
        });
        dispatcher.submit("SOLD:" + event.auctionId(), () -> {
            String title = auctionTitle(event.auctionId());
            notifications.save(new NotificationRequest(event.sellerUserId(), "AUCTION_SOLD", "경매가 낙찰됐어요",
                    title + " 경매가 " + amount(event.amount()) + " 크레딧에 낙찰되어 대금이 지급됐어요.", "AUCTION",
                    event.auctionId(), "SOLD:" + event.auctionId(), null, event.occurredAt()));
        });
    }

    private String auctionTitle(Long id) {
        return auctions.findTitleById(id).orElse("경매");
    }

    private static String amount(long value) {
        return NumberFormat.getIntegerInstance(Locale.KOREA).format(value);
    }
}
