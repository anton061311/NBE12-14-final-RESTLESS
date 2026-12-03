package com.restless.concert.application.dto;

import java.time.Instant;
import java.time.LocalDate;

/**
 * 고객 공연 상세와 목록 항목. {@code status}는 저장된 공연 상태라 예매가 열려도 바뀌지 않는다.
 * 예매 가능 여부는 회차 예매 기간으로 계산한 {@code saleStatus}(UPCOMING, ON_SALE, ENDED)를 쓴다.
 * {@code bookingOpensAt}은 아직 마감되지 않은 회차 중 가장 이른 예매 오픈, {@code bookingClosesAt}은 가장 늦은 예매 마감이다.
 * {@code imageUrl}은 대표 이미지 URL이고, 없으면 null이다.
 */
public record ConcertDetail(Long concertId, Long venueId, String title, String status, Instant createdAt,
                            String venueName, String venueAddress, String description,
                            LocalDate periodStartDate, LocalDate periodEndDate, Integer durationMinutes,
                            String saleStatus, Instant bookingOpensAt, Instant bookingClosesAt, String imageUrl) {
}
