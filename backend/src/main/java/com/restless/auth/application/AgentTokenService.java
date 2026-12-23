package com.restless.auth.application;

import com.restless.auth.infrastructure.JwtTokenProvider;
import java.time.Instant;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 회원이 맡긴 에이전트의 토큰을 만든다. 무엇을 맡겼는지는 위임을 가진 도메인이 요청마다 확인한다. */
@Service
@RequiredArgsConstructor
public class AgentTokenService {

    private final JwtTokenProvider tokenProvider;

    public String issue(Long memberId, Long delegationId, Instant expiresAt) {
        return tokenProvider.issueForAgent(memberId, delegationId, expiresAt);
    }
}
