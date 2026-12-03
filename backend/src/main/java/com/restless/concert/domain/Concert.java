package com.restless.concert.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Objects;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "concerts")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Concert {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "venue_id", nullable = false)
    private Long venueId;

    @Column(name = "seller_id", nullable = false)
    private Long sellerId;

    @Column(nullable = false, length = 200)
    private String title;

    @Column(nullable = false, length = 20)
    private String status;

    @JdbcTypeCode(SqlTypes.TIMESTAMP_UTC)
    @Column(name = "deleted_at")
    private Instant deletedAt;

    @Column(name = "is_published", nullable = false)
    private boolean published;

    @JdbcTypeCode(SqlTypes.TIMESTAMP_UTC)
    @Column(name = "published_at")
    private Instant publishedAt;

    /** 한 번이라도 공개했는지. 비공개로 돌려도 남는다. */
    @Column(name = "ever_published", nullable = false)
    private boolean everPublished;

    /** 모든 회차가 쓰는 예매 오픈 시각. 회차별 값이 다른 기존 공연은 NULL이다. */
    @JdbcTypeCode(SqlTypes.TIMESTAMP_UTC)
    @Column(name = "booking_opens_at")
    private Instant bookingOpensAt;

    @Column(name = "layout_id")
    private Long layoutId;

    @Column(length = 5000)
    private String description;

    @Column(name = "period_start_date")
    private LocalDate periodStartDate;

    @Column(name = "period_end_date")
    private LocalDate periodEndDate;

    @Column(name = "duration_minutes")
    private Integer durationMinutes;

    /** 대표 이미지 URL. NULL이면 화면이 기본 포스터를 보여 준다. 형식은 api 요청에서 검증한다. */
    @Column(name = "image_url", length = 500)
    private String imageUrl;

    @JdbcTypeCode(SqlTypes.TIMESTAMP_UTC)
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    private Concert(Long venueId, Long sellerId, String title, String status, Instant now) {
        this.venueId = Objects.requireNonNull(venueId);
        this.sellerId = Objects.requireNonNull(sellerId);
        this.title = Objects.requireNonNull(title);
        this.status = Objects.requireNonNull(status);
        this.createdAt = Objects.requireNonNull(now);
        this.published = true;
        this.everPublished = true;
    }

    public static Concert create(Long venueId, Long sellerId, String title, String status, Instant now) {
        return new Concert(venueId, sellerId, title, status, now);
    }

    public static Concert createDraft(Long venueId, Long sellerId, String title, String status, Instant now,
                                      String description, LocalDate periodStartDate, LocalDate periodEndDate,
                                      Integer durationMinutes, Long layoutId, Instant bookingOpensAt) {
        Concert concert = new Concert(venueId, sellerId, title, status, now);
        concert.published = false;
        concert.everPublished = false;
        concert.bookingOpensAt = bookingOpensAt;
        concert.description = description;
        concert.periodStartDate = periodStartDate;
        concert.periodEndDate = periodEndDate;
        concert.durationMinutes = durationMinutes;
        concert.layoutId = layoutId;
        return concert;
    }

    /** 초안의 공연장·공통 배치. 소속·회차 유무는 application 서비스에서 검증한다. */
    public void changeVenueAndLayout(Long venueId, Long layoutId) {
        requireDraft();
        this.venueId = Objects.requireNonNull(venueId);
        this.layoutId = Objects.requireNonNull(layoutId);
    }

    /** 공개 준비 검증과 잠금은 application 서비스가 담당한다. */
    public void publish(Instant now) {
        if (!published) {
            if (!everPublished) publishedAt = Objects.requireNonNull(now);
            published = true;
            everPublished = true;
        }
    }

    public boolean isCancelled() { return "CANCELLED".equals(status); }

    public void cancel() { status = "CANCELLED"; }

    public void unpublish() {
        published = false;
    }

    /** 회차 값 갱신과 변경 가능 시점 검증은 application 서비스가 담당한다. */
    public void markDeleted(Instant now) {
        this.deletedAt = Objects.requireNonNull(now);
    }

    public void changeBookingOpensAt(Instant bookingOpensAt) {
        this.bookingOpensAt = Objects.requireNonNull(bookingOpensAt);
    }

    private void requireDraft() {
        if (everPublished) throw new IllegalStateException("공개된 공연의 공통 설정은 변경할 수 없습니다.");
    }

    /** 공개 여부와 무관하게 바꿀 수 있다. null이면 이미지를 지운다. */
    public void changeImageUrl(String imageUrl) {
        this.imageUrl = imageUrl;
    }

    public void changeDetails(String title, String description, LocalDate start, LocalDate end, Integer duration) {
        this.title = title;
        this.description = description;
        this.periodStartDate = start;
        this.periodEndDate = end;
        this.durationMinutes = duration;
    }
}
