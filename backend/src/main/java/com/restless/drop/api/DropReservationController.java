package com.restless.drop.api;

import com.restless.auth.AgentDelegationId;
import com.restless.auth.LoginMember;
import com.restless.drop.application.DropAgentDelegationService;
import com.restless.drop.application.DropReservationService;
import com.restless.drop.application.DropReservationLifecycleService;
import com.restless.drop.application.dto.CreateDropReservationRequest;
import com.restless.drop.application.dto.DropReservationResponse.*;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/drops/{dropId}/reservations")
@RequiredArgsConstructor
public class DropReservationController {
    private final DropReservationService service;
    private final DropReservationLifecycleService lifecycle;
    private final DropAgentDelegationService delegations;

    @PostMapping
    public ResponseEntity<Created> create(@PathVariable Long dropId, @LoginMember Long userId,
            @RequestHeader("Idempotency-Key") String key,
            @Valid @RequestBody CreateDropReservationRequest request) {
        var result = service.create(dropId, userId, key, request);
        return ResponseEntity.status(result.replayed() ? HttpStatus.OK : HttpStatus.CREATED).body(result.body());
    }

    /** 에이전트의 점유. 옵션과 배송지는 위임에 적힌 값을 쓰므로 본문이 없다. */
    @PostMapping("/agent")
    public ResponseEntity<Created> createByAgent(@PathVariable Long dropId, @LoginMember Long userId,
            @AgentDelegationId Long delegationId, @RequestHeader("Idempotency-Key") String key) {
        var result = service.createByAgent(dropId, userId, key, delegationId,
                delegations.reservationRequest(delegationId, userId, dropId));
        return ResponseEntity.status(result.replayed() ? HttpStatus.OK : HttpStatus.CREATED).body(result.body());
    }

    @GetMapping("/{reservationId}")
    public Detail get(@PathVariable Long dropId, @PathVariable Long reservationId, @LoginMember Long userId,
            @AgentDelegationId Long delegationId) {
        delegations.requireDrop(delegationId, userId, dropId);
        return service.get(dropId, userId, reservationId);
    }

    @PostMapping("/{reservationId}/cancel")
    public DropReservationLifecycleService.Cancelled cancel(@PathVariable Long dropId,
            @PathVariable Long reservationId, @LoginMember Long userId) {
        return lifecycle.cancel(dropId, userId, reservationId);
    }
}
