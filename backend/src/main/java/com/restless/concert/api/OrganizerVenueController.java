package com.restless.concert.api;

import com.restless.auth.LoginMember;
import com.restless.concert.application.OrganizerVenueService;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/organizer/venues")
@RequiredArgsConstructor
public class OrganizerVenueController {
    private final OrganizerVenueService venues;

    @GetMapping
    public List<OrganizerVenueService.VenueInfo> list(@LoginMember Long actorId) {
        return venues.list(actorId);
    }

    @GetMapping("/{venueId}/layouts/{layoutId}/seats")
    public List<OrganizerVenueService.SeatInfo> seats(@LoginMember Long actorId, @PathVariable Long venueId, @PathVariable Long layoutId) {
        return venues.seats(actorId, venueId, layoutId);
    }
}
