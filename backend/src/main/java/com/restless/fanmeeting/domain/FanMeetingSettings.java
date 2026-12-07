package com.restless.fanmeeting.domain;

import java.time.Instant;

/** 행사 생성 값. promotionClosesAt(없으면 meetingAt - 24시간)과 imageUrl(없으면 이미지 없음)만 null 가능. */
public record FanMeetingSettings(
        String title,
        Instant entryOpensAt,
        Instant firstNoticeScheduledAt,
        int winnerLimit,
        int reserveLimit,
        long feeAmount,
        Instant meetingAt,
        Instant promotionClosesAt,
        boolean opensAtPublic,
        String imageUrl) {
}
