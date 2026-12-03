package com.restless.auction.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Objects;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * 경매 이미지 (auction_images). 지금은 대표 이미지 하나({@link #REPRESENTATIVE_ORDER})만 쓴다.
 * (auction_id, display_order)가 UNIQUE라 경매당 대표 이미지는 하나다. 여러 장은 나중에 순서를 늘려 쓴다.
 */
@Entity
@Table(name = "auction_images")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class AuctionImage {

    public static final int REPRESENTATIVE_ORDER = 0;

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "auction_image_id")
    private Long id;

    private Long auctionId;

    @Column(length = 500)
    private String imageUrl;

    private int displayOrder;

    @JdbcTypeCode(SqlTypes.TIMESTAMP_UTC)
    private Instant createdAt;

    public static AuctionImage representative(Long auctionId, String imageUrl, Instant now) {
        AuctionImage image = new AuctionImage();
        image.auctionId = Objects.requireNonNull(auctionId);
        image.imageUrl = Objects.requireNonNull(imageUrl);
        image.displayOrder = REPRESENTATIVE_ORDER;
        image.createdAt = Objects.requireNonNull(now);
        return image;
    }

    public void changeImageUrl(String imageUrl) {
        this.imageUrl = Objects.requireNonNull(imageUrl);
    }
}
