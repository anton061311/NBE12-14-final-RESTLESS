package com.restless.drop.api;

import com.restless.auth.LoginMember;
import com.restless.drop.application.DropAgentDelegationService;
import com.restless.drop.application.dto.CreateDropDelegationRequest;
import jakarta.validation.Valid;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** 회원이 직접 부른다. 에이전트 토큰으로는 위임을 만들거나 볼 수 없다 (SecurityConfig). */
@RestController
@RequestMapping("/api/me/drop-delegations")
@RequiredArgsConstructor
public class DropAgentDelegationController {

    private final DropAgentDelegationService service;

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public DropAgentDelegationService.Granted grant(@LoginMember Long userId,
            @Valid @RequestBody CreateDropDelegationRequest request) {
        return service.grant(userId, request);
    }

    @GetMapping
    public List<DropAgentDelegationService.Delegation> mine(@LoginMember Long userId) {
        return service.mine(userId);
    }

    @DeleteMapping("/{delegationId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void revoke(@LoginMember Long userId, @PathVariable Long delegationId) {
        service.revoke(userId, delegationId);
    }
}
