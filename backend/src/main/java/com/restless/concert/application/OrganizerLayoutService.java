package com.restless.concert.application;

import com.restless.common.error.BusinessException;
import com.restless.common.error.ErrorCode;
import com.restless.concert.application.dto.OrganizerLayoutInfo;
import com.restless.concert.domain.Concert;
import com.restless.concert.domain.LayoutSeat;
import com.restless.concert.infrastructure.ConcertRepository;
import com.restless.concert.infrastructure.LayoutSeatRepository;
import com.restless.concert.infrastructure.VenueLayoutRepository;
import com.restless.member.application.MemberService;
import com.restless.member.domain.MemberRole;
import java.util.List;
import java.util.Map;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 본인 공연의 공연장에 등록된 배치와 판매 가능한 구역을 조회한다. */
@Service
@RequiredArgsConstructor
public class OrganizerLayoutService {
    private static final Pattern SECTION_LABEL_PARTS = Pattern.compile("\\d+|\\D+");

    private final ConcertRepository concerts;
    private final VenueLayoutRepository layouts;
    private final LayoutSeatRepository seats;
    private final MemberService members;

    @Transactional(readOnly = true)
    public List<OrganizerLayoutInfo> list(Long actorId, Long concertId) {
        if (actorId == null || actorId <= 0) throw new BusinessException(ErrorCode.UNAUTHORIZED);
        MemberRole role = members.getActive(actorId).getRole();
        if (role != MemberRole.ORGANIZER && role != MemberRole.ADMIN) throw new BusinessException(ErrorCode.FORBIDDEN);
        if (concertId == null || concertId <= 0) throw new BusinessException(ErrorCode.INVALID_REQUEST);
        Concert concert = concerts.findByIdAndDeletedAtIsNull(concertId).filter(c -> role == MemberRole.ADMIN || c.getSellerId().equals(actorId))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        var venueLayouts = layouts.findAllByVenueIdOrderByIdAsc(concert.getVenueId());
        if (venueLayouts.isEmpty()) return List.of();
        var layoutIds = venueLayouts.stream().map(layout -> layout.getId()).toList();
        Map<Long, List<LayoutSeat>> byLayout = seats.findAllById_LayoutIdIn(layoutIds).stream()
                .filter(LayoutSeat::isSellable).collect(Collectors.groupingBy(seat -> seat.getId().getLayoutId()));
        return venueLayouts.stream().map(layout -> {
            var counts = byLayout.getOrDefault(layout.getId(), List.of()).stream()
                    .collect(Collectors.groupingBy(LayoutSeat::getSectionLabel, Collectors.counting()));
            var sortedSections = counts.entrySet().stream()
                    .sorted((left, right) -> compareSectionLabels(left.getKey(), right.getKey())).toList();
            var sections = sortedSections.stream()
                    .map(entry -> new OrganizerLayoutInfo.Section(entry.getKey(), entry.getValue())).toList();
            return new OrganizerLayoutInfo(layout.getId(), layout.getName(), layout.getStatus(), sections);
        }).toList();
    }

    private static int compareSectionLabels(String left, String right) {
        var leftParts = sectionLabelParts(left);
        var rightParts = sectionLabelParts(right);
        for (int index = 0; index < Math.min(leftParts.size(), rightParts.size()); index++) {
            String leftPart = leftParts.get(index);
            String rightPart = rightParts.get(index);
            boolean leftNumber = leftPart.chars().allMatch(Character::isDigit);
            boolean rightNumber = rightPart.chars().allMatch(Character::isDigit);
            int comparison = leftNumber && rightNumber
                    ? new BigInteger(leftPart).compareTo(new BigInteger(rightPart))
                    : leftPart.compareToIgnoreCase(rightPart);
            if (comparison != 0) return comparison;
        }
        int lengthComparison = Integer.compare(leftParts.size(), rightParts.size());
        return lengthComparison != 0 ? lengthComparison : left.compareToIgnoreCase(right);
    }

    private static List<String> sectionLabelParts(String label) {
        Matcher matcher = SECTION_LABEL_PARTS.matcher(label);
        var parts = new ArrayList<String>();
        while (matcher.find()) parts.add(matcher.group());
        return parts;
    }
}
