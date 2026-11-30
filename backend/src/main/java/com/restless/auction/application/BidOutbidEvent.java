package com.restless.auction.application;

import java.time.Instant;

public record BidOutbidEvent(Long auctionId, Long outbidBidId, Long userId, long currentAmount,
                             Instant occurredAt) {
}
