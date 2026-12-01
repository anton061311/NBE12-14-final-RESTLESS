package com.restless.auction.application;

import java.time.Instant;

public record AuctionSettledEvent(Long auctionId, Long sellerUserId, Long winnerUserId, Long amount,
                                  Instant occurredAt) {
}
