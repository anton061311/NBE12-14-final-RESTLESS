package com.restless.drop.application;

import com.restless.common.error.BusinessException;
import com.restless.common.error.ErrorCode;
import com.restless.drop.application.dto.CreateDropReservationRequest;
import com.restless.drop.domain.*;
import com.restless.drop.infrastructure.*;
import com.restless.order.application.OrderService;
import com.restless.order.application.OrderView;
import com.restless.order.domain.OrderStatus;
import com.restless.order.domain.OrderType;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class DropReservationTransactionsTest {
    @Test
    void inv14InventoryLockWaitCrossingSaleCloseRejectsAfterOtherWritesAreFlushed() {
        var drops = mock(DropRepository.class);
        var variants = mock(DropVariantRepository.class);
        var slots = mock(DropPurchaseSlotRepository.class);
        var inventories = mock(DropInventoryRepository.class);
        var reservations = mock(DropReservationRepository.class);
        var orders = mock(OrderService.class);
        var clock = mock(Clock.class);
        var opens = Instant.EPOCH;
        var closes = opens.plusSeconds(60);
        var drop = Drop.draft(1L, "상품", "설명", "url", opens, closes, opens);
        drop.publish();
        var variant = mock(DropVariant.class);
        when(variant.getId()).thenReturn(3L);
        when(variant.getDropId()).thenReturn(1L);
        when(variant.isActive()).thenReturn(true);
        when(drops.findById(1L)).thenReturn(Optional.of(drop));
        when(variants.findById(3L)).thenReturn(Optional.of(variant));
        var slot = mock(DropPurchaseSlot.class);
        when(slot.getActiveReservationId()).thenReturn(null);
        when(slots.lockById(new DropPurchaseSlot.Id(1L, 2L))).thenReturn(slot);
        when(clock.instant()).thenReturn(opens);
        when(inventories.bucketCount(3L)).thenReturn(1);
        when(inventories.pickFrom(3L, 0)).thenReturn(Optional.of(0));
        when(inventories.holdInBucket(any(), eq(3L), eq(0))).thenAnswer(call -> {
            // The inventory UPDATE returns only after the competing transaction releases its lock.
            when(clock.instant()).thenReturn(closes);
            return 2;
        });
        when(orders.create(any())).thenReturn(7L);
        when(orders.find(7L)).thenReturn(Optional.of(new OrderView(7L, 2L, OrderType.DROP, OrderStatus.PENDING_PAYMENT, 0)));
        when(reservations.saveAndFlush(any(DropReservation.class))).thenAnswer(call -> call.getArgument(0));
        var service = new DropReservationTransactions(drops, variants, slots, inventories, reservations,
                orders, clock, new DropReservationSettings(Duration.ofMinutes(5), false), mock(DropQueueEntryRepository.class), mock(DropAgentDelegationRepository.class), new SimpleMeterRegistry());

        assertThatThrownBy(() -> service.create(1L, 2L, "key",
                new CreateDropReservationRequest(3L, "회원", "010", "서울")))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.DROP_NOT_ON_SALE));
        // #322: the SKU lock is taken last; the transaction rollback undoes the earlier writes
        // (DropReservationIntegrationTest checks that against MySQL).
        assertInventoryLockedLast(orders, reservations, slots, inventories);
    }

    @Test
    void inv06InventoryLockWaitCrossingAdmissionExpiryRejectsAfterOtherWritesAreFlushed() {
        var drops = mock(DropRepository.class);
        var variants = mock(DropVariantRepository.class);
        var slots = mock(DropPurchaseSlotRepository.class);
        var inventories = mock(DropInventoryRepository.class);
        var reservations = mock(DropReservationRepository.class);
        var orders = mock(OrderService.class);
        var clock = mock(Clock.class);
        var opens = Instant.EPOCH;
        var closes = opens.plusSeconds(600);
        var drop = Drop.draft(1L, "상품", "설명", "url", opens, closes, opens);
        drop.publish();
        var variant = mock(DropVariant.class);
        when(variant.getId()).thenReturn(3L);
        when(variant.getDropId()).thenReturn(1L);
        when(variant.isActive()).thenReturn(true);
        when(drops.findById(1L)).thenReturn(Optional.of(drop));
        when(variants.findById(3L)).thenReturn(Optional.of(variant));
        var slot = mock(DropPurchaseSlot.class);
        when(slot.getActiveReservationId()).thenReturn(null);
        when(slots.lockById(new DropPurchaseSlot.Id(1L, 2L))).thenReturn(slot);
        when(clock.instant()).thenReturn(opens);
        when(inventories.bucketCount(3L)).thenReturn(1);
        when(inventories.pickFrom(3L, 0)).thenReturn(Optional.of(0));
        when(inventories.holdInBucket(any(), eq(3L), eq(0))).thenAnswer(call -> {
            // The inventory UPDATE returns only after the competing transaction releases its lock.
            when(clock.instant()).thenReturn(opens.plusSeconds(300));
            return 2;
        });
        when(orders.create(any())).thenReturn(7L);
        when(orders.find(7L)).thenReturn(Optional.of(new OrderView(7L, 2L, OrderType.DROP, OrderStatus.PENDING_PAYMENT, 0)));
        when(reservations.saveAndFlush(any(DropReservation.class))).thenAnswer(call -> call.getArgument(0));
        var queue = mock(DropQueueEntryRepository.class);
        var admission = DropQueueEntry.waiting(1L, 2L, 3L, opens);
        admission.admit(opens, Duration.ofMinutes(5));
        when(queue.lockLatest(1L, 2L)).thenReturn(Optional.of(admission));
        var service = new DropReservationTransactions(drops, variants, slots, inventories, reservations,
                orders, clock, new DropReservationSettings(Duration.ofMinutes(5), true), queue, mock(DropAgentDelegationRepository.class), new SimpleMeterRegistry());

        assertThatThrownBy(() -> service.create(1L, 2L, "key",
                new CreateDropReservationRequest(3L, "회원", "010", "서울")))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.DROP_ADMISSION_REQUIRED));
        assertInventoryLockedLast(orders, reservations, slots, inventories);
    }

    private static void assertInventoryLockedLast(OrderService orders, DropReservationRepository reservations,
            DropPurchaseSlotRepository slots, DropInventoryRepository inventories) {
        var order = inOrder(orders, reservations, slots, inventories);
        order.verify(orders).create(any());
        order.verify(reservations).saveAndFlush(any(DropReservation.class));
        order.verify(orders).find(7L);
        order.verify(slots).flush();
        order.verify(inventories).bucketCount(3L);
        order.verify(inventories).pickFrom(3L, 0);
        order.verify(inventories).holdInBucket(any(), eq(3L), eq(0));
        order.verifyNoMoreInteractions();
    }
}
