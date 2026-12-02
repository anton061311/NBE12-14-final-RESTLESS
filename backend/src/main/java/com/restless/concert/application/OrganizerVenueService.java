package com.restless.concert.application;

import com.restless.common.error.BusinessException;
import com.restless.common.error.ErrorCode;
import com.restless.concert.infrastructure.LayoutSeatRepository;
import com.restless.concert.infrastructure.VenueLayoutRepository;
import com.restless.concert.infrastructure.VenueRepository;
import com.restless.member.application.MemberService;
import com.restless.member.domain.MemberRole;
import java.math.BigDecimal;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class OrganizerVenueService {
    private final VenueRepository venues;
    private final VenueLayoutRepository layouts;
    private final LayoutSeatRepository seats;
    private final MemberService members;

    @Transactional(readOnly = true)
    public List<VenueInfo> list(Long actorId) {
        requireOrganizer(actorId);
        Map<Long, Long> counts = seats.countSellableByLayout().stream()
                .collect(Collectors.toMap(row -> (Long) row[0], row -> (Long) row[1]));
        var byVenue = layouts.findAll().stream().sorted(Comparator.comparing(layout -> layout.getId()))
                .collect(Collectors.groupingBy(layout -> layout.getVenueId()));
        return venues.findAll().stream().filter(venue -> "ACTIVE".equals(venue.getStatus()))
                .sorted(Comparator.comparing(venue -> venue.getName()))
                .map(venue -> new VenueInfo(venue.getId(), venue.getName(), venue.getAddress(),
                        byVenue.getOrDefault(venue.getId(), List.of()).stream()
                                .map(layout -> new LayoutInfo(layout.getId(), layout.getName(), layout.getStatus(),
                                        counts.getOrDefault(layout.getId(), 0L))).toList()))
                .toList();
    }

    @Transactional(readOnly = true)
    public List<SeatInfo> seats(Long actorId, Long venueId, Long layoutId) {
        requireOrganizer(actorId);
        layouts.findById(layoutId).filter(layout -> layout.getVenueId().equals(venueId))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        return seats.findAllById_LayoutId(layoutId).stream().filter(seat -> seat.isSellable())
                .sorted(Comparator.comparing(seat -> seat.getId().getVenueSeatId()))
                .map(seat -> new SeatInfo(seat.getId().getVenueSeatId(), seat.getSectionLabel(), seat.getRowLabel(), seat.getSeatNumber(), seat.getPosX(), seat.getPosY())).toList();
    }

    private void requireOrganizer(Long actorId) {
        if (actorId == null || actorId <= 0) throw new BusinessException(ErrorCode.UNAUTHORIZED);
        MemberRole role = members.getActive(actorId).getRole();
        if (role != MemberRole.ORGANIZER && role != MemberRole.ADMIN) throw new BusinessException(ErrorCode.FORBIDDEN);
    }

    public record VenueInfo(Long venueId, String name, String address, List<LayoutInfo> layouts) { }
    public record LayoutInfo(Long layoutId, String name, String status, long sellableSeats) { }
    public record SeatInfo(Long venueSeatId, String sectionLabel, String rowLabel, String seatNumber, BigDecimal posX, BigDecimal posY) { }
}
