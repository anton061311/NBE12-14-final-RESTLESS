package com.restless.drop.application;

import com.restless.auth.application.AgentTokenService;
import com.restless.common.error.BusinessException;
import com.restless.common.error.ErrorCode;
import com.restless.drop.application.dto.CreateDropDelegationRequest;
import com.restless.drop.application.dto.CreateDropReservationRequest;
import com.restless.drop.domain.DropAgentDelegation;
import com.restless.drop.infrastructure.DropAgentDelegationRepository;
import com.restless.drop.infrastructure.DropRepository;
import com.restless.drop.infrastructure.DropVariantRepository;
import com.restless.member.application.MemberService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 회원이 에이전트에게 구매를 맡기고 거두는 일, 에이전트 요청이 맡긴 범위 안인지 확인하는 일. */
@Service
@RequiredArgsConstructor
public class DropAgentDelegationService {

    private static final Duration MAX_LIFETIME = Duration.ofHours(24);

    private final DropAgentDelegationRepository delegations;
    private final DropRepository drops;
    private final DropVariantRepository variants;
    private final AgentTokenService tokens;
    private final MemberService members;
    private final Clock clock;

    /** 토큰은 이 응답에서만 볼 수 있다. */
    public record Granted(Delegation delegation, String accessToken) { }

    public record Delegation(Long delegationId, Long dropId, Long variantId, String agentName, long maxPriceAmount,
                             int maxHolds, int usedHolds, Instant expiresAt, boolean active) { }

    @Transactional
    public Granted grant(Long userId, CreateDropDelegationRequest request) {
        members.requireActiveUntilCommit(userId);
        var now = clock.instant();
        var drop = drops.findById(request.dropId()).filter(d -> d.getStatus().isPublished())
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        if ("ENDED".equals(drop.saleStatus(now))) throw new BusinessException(ErrorCode.DROP_NOT_ON_SALE);
        variants.findById(request.variantId()).filter(v -> v.getDropId().equals(drop.getId()) && v.isActive())
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        var latest = now.plus(MAX_LIFETIME);
        var expiresAt = drop.getClosesAt().isBefore(latest) ? drop.getClosesAt() : latest;
        var delegation = delegations.save(DropAgentDelegation.grant(userId, drop.getId(), request.variantId(),
                request.agentName(), request.maxPriceAmount(), request.recipient(), request.phone(),
                request.address(), expiresAt, now));
        return new Granted(view(delegation, now), tokens.issue(userId, delegation.getId(), expiresAt));
    }

    @Transactional(readOnly = true)
    public List<Delegation> mine(Long userId) {
        var now = clock.instant();
        return delegations.findTop50ByUserIdOrderByIdDesc(userId).stream().map(d -> view(d, now)).toList();
    }

    /** 이미 거둔 위임을 다시 거두어도 성공이다. */
    @Transactional
    public void revoke(Long userId, Long delegationId) {
        if (delegations.revoke(delegationId, userId, clock.instant()) == 0
                && delegations.findByIdAndUserId(delegationId, userId).isEmpty()) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
    }

    /** 회원 본인의 요청이면 {@code delegationId}가 null이고 확인할 것이 없다. */
    @Transactional(readOnly = true)
    public void requireDrop(Long delegationId, Long userId, Long dropId) {
        if (delegationId != null) activeFor(delegationId, userId, dropId);
    }

    /**
     * 점유할 수 없는 위임이면 대기열에도 넣지 않는다. 들어가면 쓰지 못할 입장 허가를 받아 다른 회원의 자리를 막는다.
     * 기다리는 동안 바뀔 수 있으므로 점유할 때 다시 확인한다. 회원 본인의 요청이면 {@code delegationId}가 null이다.
     */
    @Transactional(readOnly = true)
    public void requireHoldable(Long delegationId, Long userId, Long dropId, Long variantId) {
        if (delegationId == null) return;
        var delegation = activeFor(delegationId, userId, dropId);
        if (!delegation.getVariantId().equals(variantId)) {
            throw new BusinessException(ErrorCode.AGENT_DELEGATION_OUT_OF_SCOPE);
        }
        var variant = variants.findById(variantId).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        delegation.holdRejection(dropId, variantId, variant.getPriceAmount(), clock.instant())
                .ifPresent(code -> { throw new BusinessException(code); });
    }

    /** 옵션과 배송지는 에이전트가 아니라 회원이 맡길 때 적은 값에서 온다. */
    @Transactional(readOnly = true)
    public CreateDropReservationRequest reservationRequest(Long delegationId, Long userId, Long dropId) {
        var delegation = activeFor(delegationId, userId, dropId);
        return new CreateDropReservationRequest(delegation.getVariantId(), delegation.getRecipient(),
                delegation.getPhone(), delegation.getAddress());
    }

    private DropAgentDelegation activeFor(Long delegationId, Long userId, Long dropId) {
        var delegation = delegations.findByIdAndUserId(delegationId, userId).filter(d -> d.isActive(clock.instant()))
                .orElseThrow(() -> new BusinessException(ErrorCode.AGENT_DELEGATION_INACTIVE));
        if (!delegation.getDropId().equals(dropId)) {
            throw new BusinessException(ErrorCode.AGENT_DELEGATION_OUT_OF_SCOPE);
        }
        return delegation;
    }

    private static Delegation view(DropAgentDelegation d, Instant now) {
        return new Delegation(d.getId(), d.getDropId(), d.getVariantId(), d.getAgentName(), d.getMaxPriceAmount(),
                d.getMaxHolds(), d.getUsedHolds(), d.getExpiresAt(), d.isActive(now));
    }
}
