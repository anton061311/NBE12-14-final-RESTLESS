package com.restless.drop.application;

import com.restless.common.error.BusinessException;
import com.restless.common.error.ErrorCode;
import com.restless.drop.application.dto.CreateDropRequest;
import com.restless.drop.application.dto.DropCatalogResponse.Admin;
import com.restless.drop.application.dto.DropCatalogResponse.Managed;
import com.restless.drop.application.dto.DropCatalogResponse.ManagedPage;
import com.restless.drop.domain.*;
import com.restless.drop.infrastructure.*;
import com.restless.member.application.MemberService;
import com.restless.member.domain.MemberRole;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.HashSet;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Sort;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class DropAdminService {
    static final ZoneId ORGANIZER_ZONE = ZoneId.of("Asia/Seoul");
    static final LocalTime FIRST_OPEN_TIME = LocalTime.of(8, 0);
    static final LocalTime LAST_OPEN_TIME = LocalTime.of(22, 0);

    private final DropRepository drops;
    private final DropVariantRepository variants;
    private final DropInventoryRepository inventories;
    private final MemberService members;
    private final DropQueueGateRepository queueGates;
    private final DropInventorySettings inventorySettings;
    private final Clock clock;
    private final ApplicationEventPublisher events;
    private final DropOpenTimeGuard openTimeGuard;

    /** 관리자 등록. 주최자가 없는 드롭이 되고 관리자만 관리한다. 권한은 {@code /api/admin/**} 경로가 막는다. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Admin create(CreateDropRequest request) {
        validate(request);
        return register(request, null);
    }

    /**
     * 주최자 등록 (#429). 드롭은 공연과 연결하지 않는다 (#740). 주최자가 등록하면 본인이 드롭 주최자가 된다.
     * 관리자가 등록하면 관리자 API처럼 주최자가 없는 드롭이 되고 관리자만 관리한다.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Admin createAsOrganizer(Long actorId, CreateDropRequest request) {
        Long organizerId = isAdmin(actorId) ? null : actorId;
        validate(request);
        requireOrganizerOpenHour(request.opensAt());
        return register(request, organizerId);
    }

    /**
     * 주최자 오픈 시각은 KST 08:00부터 22:00까지, 00분이나 30분만 받는다 (#438, #706). 트래픽이 몰리는 시각을 운영이 예측할 수 있게 한다.
     * 관리자 등록에는 적용하지 않는다.
     */
    static void requireOrganizerOpenHour(Instant opensAt) {
        var time = opensAt.atZone(ORGANIZER_ZONE).toLocalTime();
        boolean halfHour = time.getMinute() % 30 == 0 && time.getSecond() == 0 && time.getNano() == 0;
        if (!halfHour || time.isBefore(FIRST_OPEN_TIME) || time.isAfter(LAST_OPEN_TIME)) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST, "오픈 시각은 08시부터 22시까지 00분이나 30분만 고를 수 있습니다.");
        }
    }

    private void validate(CreateDropRequest request) {
        var now = clock.instant();
        if (!request.opensAt().isBefore(request.closesAt()) || !request.closesAt().isAfter(now)) {
            throw new BusinessException(ErrorCode.INVALID_REQUEST);
        }
        // 관리자와 주최자 모두 00분이나 30분만 받는다. 중복 검사가 1초 차이로 빠져나가지 않게 한다 (#807).
        DropOpenTimeGuard.requireHalfHour(request.opensAt());
        var codes = new HashSet<String>();
        for (var sku : request.variants()) {
            if (!codes.add(sku.skuCode())) {
                throw new BusinessException(ErrorCode.INVALID_REQUEST, "SKU 코드가 중복됩니다.");
            }
        }
    }

    private Admin register(CreateDropRequest request, Long organizerId) {
        // 취소되지 않은 드롭과 같은 오픈 시각이면 거절한다. 잠금은 커밋까지 유지한다 (#807).
        openTimeGuard.lockAndRequireFree(request.opensAt());
        var now = clock.instant();
        Drop drop = drops.save(Drop.draft(organizerId, request.title(), request.description(),
                request.imageUrl(), request.opensAt(), request.closesAt(), now));
        for (var sku : request.variants()) {
            DropVariant variant;
            try {
                variant = variants.save(DropVariant.create(drop.getId(), sku.skuCode(),
                        sku.optionName(), sku.priceAmount()));
            } catch (DataIntegrityViolationException e) {
                // The database collation also considers some different Unicode spellings equal.
                if (e.getCause() instanceof ConstraintViolationException violation
                        && violation.getConstraintName() != null
                        && violation.getConstraintName().endsWith("uk_drop_variants_sku")) {
                    throw new BusinessException(ErrorCode.INVALID_REQUEST, "SKU 코드가 중복됩니다.");
                }
                throw e;
            }
            // Head row first: the buckets reference it. Same transaction, so the SKU appears with all its stock.
            var inventory = inventories.saveAndFlush(DropInventory.initial(variant.getId(), sku.totalQuantity(),
                    inventorySettings.bucketCount()));
            for (int bucket = 0; bucket < inventory.getBucketCount(); bucket++) {
                inventories.insertBucket(variant.getId(), bucket, inventory.bucketQuantity(bucket));
            }
            queueGates.create(variant.getId());
        }
        return new Admin(drop.getId(), drop.getStatus());
    }

    @Transactional
    public Admin publish(Long dropId) {
        Drop drop = drops.findByIdForUpdate(dropId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        drop.publish();
        return new Admin(drop.getId(), drop.getStatus());
    }

    /** 남의 드롭은 없는 드롭과 같은 404다. 다른 주최자의 드롭이 있는지 알려 주지 않는다. */
    @Transactional
    public Admin publishAsOrganizer(Long actorId, Long dropId) {
        boolean admin = isAdmin(actorId);
        Drop drop = drops.findByIdForUpdate(dropId)
                .filter(d -> d.isManageableBy(actorId, admin))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        drop.publish();
        return new Admin(drop.getId(), drop.getStatus());
    }

    /** 삭제 (#430). 주최자는 본인 드롭, 관리자는 모든 드롭을 삭제한다. 남의 드롭은 404다. */
    @Transactional
    public Admin cancelAsOrganizer(Long actorId, Long dropId) {
        boolean admin = isAdmin(actorId);
        Drop drop = drops.findByIdForUpdate(dropId)
                .filter(d -> d.isManageableBy(actorId, admin))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        Instant cancelledAt = clock.instant();
        drop.cancel(cancelledAt);
        events.publishEvent(new DropCancelledEvent(dropId, cancelledAt));
        return new Admin(drop.getId(), drop.getStatus());
    }

    /** 주최자는 본인 드롭을, 관리자는 전체 드롭을 등록 최신순으로 본다. 게시 전 드롭도 포함한다. */
    @Transactional(readOnly = true)
    public ManagedPage listManaged(Long actorId) {
        var sort = Sort.by(Sort.Direction.DESC, "createdAt", "id");
        var result = isAdmin(actorId) ? drops.findAll(sort) : drops.findAllByOrganizerId(actorId, sort);
        return new ManagedPage(result.stream().map(d -> new Managed(d.getId(), d.getOrganizerId(),
                d.getTitle(), d.getStatus(), d.getOpensAt(), d.getClosesAt(), d.getCreatedAt())).toList());
    }

    private boolean isAdmin(Long actorId) {
        if (actorId == null) throw new BusinessException(ErrorCode.UNAUTHORIZED);
        MemberRole role = members.getActive(actorId).getRole();
        if (role != MemberRole.ORGANIZER && role != MemberRole.ADMIN) throw new BusinessException(ErrorCode.FORBIDDEN);
        return role == MemberRole.ADMIN;
    }
}
