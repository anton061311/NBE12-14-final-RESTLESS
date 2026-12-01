package com.restless.drop.api;

import com.restless.auth.LoginMember;
import com.restless.common.error.BusinessException;
import com.restless.common.error.ErrorCode;
import com.restless.drop.application.DropEntryDemandCache;
import com.restless.drop.application.DropQueueService;
import com.restless.drop.application.dto.EnterDropQueueRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/drops/{dropId}/queue")
@RequiredArgsConstructor
public class DropQueueController {
    private final DropQueueService service;
    private final DropEntryDemandCache demand;
    @PostMapping("/entries")
    public ResponseEntity<DropQueueService.View> enter(@PathVariable Long dropId, @LoginMember Long userId,
            @Valid @RequestBody EnterDropQueueRequest request) {
        // #660: memory only. A SKU closed by demand is rejected before the entry transaction opens a connection.
        if (demand.rejectsVariant(dropId, request.variantId())) throw new BusinessException(ErrorCode.DROP_SOLD_OUT);
        var result = service.enter(dropId, userId, request.variantId());
        return ResponseEntity.status(result.existing() ? 200 : 201).body(result.body());
    }
    @GetMapping("/me")
    public DropQueueService.View me(@PathVariable Long dropId, @LoginMember Long userId) {
        return service.me(dropId, userId).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
    }
}
