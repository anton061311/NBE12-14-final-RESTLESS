package com.restless.concert.application;

import com.restless.common.error.BusinessException;
import com.restless.common.error.ErrorCode;
import com.restless.common.observability.SeatQueryMetrics;
import com.restless.concert.application.dto.*;
import com.restless.concert.domain.Concert;
import com.restless.concert.domain.Performance;
import com.restless.concert.domain.Venue;
import com.restless.concert.infrastructure.ConcertRepository;
import com.restless.concert.infrastructure.LayoutSeatRepository;
import com.restless.concert.infrastructure.PerformanceRepository;
import com.restless.concert.infrastructure.VenueRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class ConcertQueryService {

    private final PerformanceRepository performanceRepository;
    private final LayoutSeatRepository layoutSeatRepository;
    private final LayoutSeatPositionCache layoutSeatPositions;
    private final ConcertRepository concertRepository;
    private final VenueRepository venueRepository;
    private final SeatQueryMetrics seatQueryMetrics;
    private final JdbcTemplate jdbc;
    private final Clock clock;

    /** 페이지에 포함된 회차·물리 좌석만 일괄 조회한다. 다른 도메인에 Repository를 노출하지 않는다. */
    @Transactional(readOnly = true)
    public List<TicketSeatDescription> getTicketSeatDescriptions(Set<Long> performanceIds, Set<Long> venueSeatIds) {
        if (performanceIds.isEmpty() || venueSeatIds.isEmpty()) {
            return List.of();
        }
        return performanceRepository.findTicketSeatDescriptions(performanceIds, venueSeatIds);
    }

    /** 티켓 알림 전용 회차 정보. 비공개·취소·삭제 상태도 포함하며 잠금 없이 조회한다. */
    @Transactional(readOnly = true)
    public TicketNotificationPerformance getTicketNotificationPerformance(Long performanceId) {
        return performanceRepository.findNotificationInfo(performanceId)
                .orElseThrow(() -> new IllegalStateException("티켓 알림의 공연 회차가 없습니다."));
    }

    @Transactional(readOnly = true)
    public ConcertPage getList(int page, int size) {
        if (page < 0 || size < 1 || size > 100) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "page는 0 이상, size는 1에서 100 사이여야 합니다.");
        }
        var concerts = concertRepository.findAllByPublishedTrueAndDeletedAtIsNull(PageRequest.of(page, size,
                Sort.by(Sort.Direction.DESC, "createdAt", "id")));
        var venueIds = concerts.stream().map(Concert::getVenueId).collect(Collectors.toSet());
        Map<Long, Venue> venues = venueRepository.findAllById(venueIds).stream()
                .collect(Collectors.toMap(Venue::getId, venue -> venue));
        var concertIds = concerts.stream().map(Concert::getId).toList();
        Map<Long, List<Performance>> performances = concertIds.isEmpty() ? Map.of()
                : performanceRepository.findAllByConcertIdInAndDeletedAtIsNull(concertIds).stream()
                        .collect(Collectors.groupingBy(Performance::getConcertId));
        Instant now = clock.instant();
        return new ConcertPage(concerts.stream().map(concert -> toDetail(concert, venues.get(concert.getVenueId()),
                        performances.getOrDefault(concert.getId(), List.of()), now)).toList(), concerts.getNumber(), concerts.getSize(),
                concerts.getTotalElements(), concerts.getTotalPages());
    }

    @Transactional(readOnly = true)
    public ConcertDetail getDetail(Long concertId) {
        Concert concert = getPublicConcert(concertId);
        Venue venue = venueRepository.findById(concert.getVenueId())
                .orElseThrow(() -> new IllegalStateException("공연장이 없습니다."));
        return toDetail(concert, venue, performanceRepository.findAllByConcertIdAndDeletedAtIsNullOrderByStartsAtAsc(concertId),
                clock.instant());
    }

    private ConcertDetail toDetail(Concert concert, Venue venue, List<Performance> performances, Instant now) {
        if (venue == null) throw new IllegalStateException("공연장이 없습니다.");
        List<Performance> active = concert.isCancelled() ? List.of()
                : performances.stream().filter(performance -> !performance.isCancelled()).toList();
        Instant opensAt = active.stream().filter(p -> now.isBefore(p.getBookingClosesAt()))
                .map(Performance::getBookingOpensAt).min(Instant::compareTo).orElse(null);
        Instant closesAt = active.stream().map(Performance::getBookingClosesAt).max(Instant::compareTo).orElse(null);
        return new ConcertDetail(concert.getId(), concert.getVenueId(), concert.getTitle(), concert.getStatus(),
                concert.getCreatedAt(), venue.getName(), venue.getAddress(), concert.getDescription(),
                concert.getPeriodStartDate(), concert.getPeriodEndDate(), concert.getDurationMinutes(),
                saleStatus(active, now), opensAt, closesAt, concert.getImageUrl());
    }

    /** 예매 기간 안의 회차가 하나라도 있으면 ON_SALE, 아직 열리지 않은 회차만 남았으면 UPCOMING, 그 밖은 ENDED. */
    static String saleStatus(List<Performance> active, Instant now) {
        boolean upcoming = false;
        for (Performance p : active) {
            if (!now.isBefore(p.getBookingClosesAt())) continue;
            if (!now.isBefore(p.getBookingOpensAt())) return "ON_SALE";
            upcoming = true;
        }
        return upcoming ? "UPCOMING" : "ENDED";
    }

    @Transactional(readOnly = true)
    public List<PerformanceInfo> getPerformances(Long concertId) {
        getPublicConcert(concertId);
        return performanceRepository.findAllByConcertIdAndDeletedAtIsNullOrderByStartsAtAsc(concertId).stream()
                .map(performance -> new PerformanceInfo(performance.getId(), performance.getConcertId(),
                        performance.getVenueId(), performance.getLayoutId(), performance.getStartsAt(),
                        performance.getBookingOpensAt(), performance.getBookingClosesAt(),
                        performance.getMaxTicketsPerUser(), performance.getStatus()))
                .toList();
    }

    private Concert getPublicConcert(Long concertId) {
        if (concertId == null || concertId <= 0) throw new BusinessException(ErrorCode.INVALID_REQUEST);
        return concertRepository.findByIdAndPublishedTrueAndDeletedAtIsNull(concertId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "공연을 찾을 수 없습니다."));
    }

    @Transactional(readOnly = true)
    public void requirePerformance(Long performanceId) {
        if (!performanceRepository.existsById(performanceId) || !concertRepository.isPerformancePublished(performanceId).orElse(false)) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "공연 회차를 찾을 수 없습니다.");
        }
    }

    /** 고객 좌석 조회용 배치. 없는 회차와 초안 공연의 회차는 404다. */
    @Transactional(readOnly = true)
    public PerformanceLayout getPerformanceLayout(Long performanceId) {
        Long layoutId = seatQueryMetrics.measure("performance", () -> performanceRepository.findPublishedLayoutId(performanceId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "공연 회차를 찾을 수 없습니다.")));
        return seatQueryMetrics.measure("layout_seats", () -> layoutSeatPositions.get(layoutId));
    }

    /**
     * 구매 가능 정보 조회에는 좌석 배치 없이 회차당 한도만 제공한다. 좌석 화면 진입마다 불리므로
     * 트랜잭션·JPA 없이 쿼리 한 번으로 읽는다(#580). 공개 회차가 아니거나 없으면 404다.
     */
    public int getMaxTicketsPerUser(Long performanceId) {
        return jdbc.query("""
                SELECT p.max_tickets_per_user
                FROM performances p JOIN concerts c ON c.id = p.concert_id
                WHERE p.id = ? AND c.is_published = TRUE AND c.deleted_at IS NULL AND p.deleted_at IS NULL
                """, (rs, row) -> rs.getInt(1), performanceId).stream().findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
    }

    /** 선점에 필요한 회차 정책만 제공한다. */
    @Transactional(readOnly = true)
    public BookingPerformance getBookingPerformance(Long performanceId) {
        Performance performance = performanceRepository.findById(performanceId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "공연 회차를 찾을 수 없습니다."));
        if (!concertRepository.isPerformancePublished(performanceId).orElse(false)) throw new BusinessException(ErrorCode.NOT_FOUND);
        return bookingPerformance(performance);
    }

    /**
     * 선점 트랜잭션을 열기 전 빠른 거절 판단용(#572). 트랜잭션·잠금 없이 쿼리 한 번으로 공개 회차의 예매 정책을 읽는다.
     * 공개 회차가 아니거나 없으면 비어 있다. 실제 선점은 {@link #getBookingPerformanceForReservation}으로 다시 읽는다.
     */
    public Optional<BookingPerformance> findPublishedBookingPerformance(Long performanceId) {
        return jdbc.query("""
                SELECT p.layout_id, p.booking_opens_at, p.booking_closes_at, p.max_tickets_per_user
                FROM performances p JOIN concerts c ON c.id = p.concert_id
                WHERE p.id = ? AND c.is_published = TRUE AND c.deleted_at IS NULL AND p.deleted_at IS NULL AND p.status <> 'CANCELLED'
                """, (rs, row) -> new BookingPerformance(rs.getLong(1),
                        rs.getObject(2, LocalDateTime.class).toInstant(ZoneOffset.UTC),
                        rs.getObject(3, LocalDateTime.class).toInstant(ZoneOffset.UTC), rs.getInt(4)),
                performanceId).stream().findFirst();
    }

    /** 진행 중인 결제 확정은 공개·취소 여부와 무관하게 회차 잠금을 먼저 얻는다. */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void lockPerformanceForPayment(Long performanceId) {
        performanceRepository.findSharedForExistingReservation(performanceId)
                .orElseThrow(() -> new IllegalStateException("진행 중 결제의 회차가 없습니다."));
    }

    /** 선점 트랜잭션이 끝날 때까지 회차 설정 변경을 막는다. */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public BookingPerformance getBookingPerformanceForReservation(Long performanceId) {
        Performance performance = performanceRepository.findSharedById(performanceId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "공연 회차를 찾을 수 없습니다."));
        if (!concertRepository.isPerformancePublished(performanceId).orElse(false)) throw new BusinessException(ErrorCode.NOT_FOUND);
        return bookingPerformance(performance);
    }

    /**
     * 선점 트랜잭션 안에서 고른 물리 좌석 중 배치에서 판매 가능한 것만 돌려준다.
     * 배치 좌석 전체를 엔티티로 읽지 않는다(#510).
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public Set<Long> sellableVenueSeatIds(Long layoutId, Collection<Long> venueSeatIds) {
        if (venueSeatIds.isEmpty()) return Set.of();
        // JPQL 목록 매개변수는 Hibernate가 실행마다 SQL로 다시 번역하므로 직접 쓴다(#589). 같은 트랜잭션 커넥션을 쓴다.
        List<Object> args = new ArrayList<>(venueSeatIds.size() + 1);
        args.add(layoutId);
        args.addAll(venueSeatIds);
        String marks = String.join(", ", Collections.nCopies(venueSeatIds.size(), "?"));
        return Set.copyOf(jdbc.queryForList(
                "SELECT venue_seat_id FROM layout_seats WHERE layout_id = ? AND is_sellable = TRUE AND venue_seat_id IN (" + marks + ")",
                Long.class, args.toArray()));
    }

    private BookingPerformance bookingPerformance(Performance performance) {
        return new BookingPerformance(performance.getLayoutId(), performance.getBookingOpensAt(),
                performance.getBookingClosesAt(), performance.getMaxTicketsPerUser());
    }
}
