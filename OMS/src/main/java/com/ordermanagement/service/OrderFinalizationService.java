package com.ordermanagement.service;

import com.ordermanagement.entity.Order;
import com.ordermanagement.entity.OrderStatus;
import com.ordermanagement.repository.OrderRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;

/**
 * Background worker that finalizes PENDING orders asynchronously.
 *
 * Concurrency strategy:
 *  1. Pessimistic write lock (SELECT … FOR UPDATE) ensures only one thread can
 *     finalize a given order at a time — concurrent finalizers block, then see
 *     the already-CONFIRMED status and skip.
 *  2. Optimistic locking (@Version) acts as a safety net for any writes that
 *     slip past the pessimistic guard (e.g. manual status updates racing with
 *     finalization); those throw ObjectOptimisticLockingFailureException which
 *     is caught and logged rather than crashing the worker.
 *  3. Each finalization runs in its own transaction so the lock is released
 *     promptly after the commit, avoiding long-held locks under load.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OrderFinalizationService {

    private final OrderRepository orderRepository;

    @Async("orderFinalizationExecutor")
    @Transactional
    public void finalizeOrder(Long orderId) {
        log.info("[Finalizer] Starting finalization for orderId={} thread={}",
                orderId, Thread.currentThread().getName());
        try {
            // Acquire pessimistic write lock — blocks other finalizer threads for same order
            Order order = orderRepository.findByIdWithPessimisticLock(orderId)
                    .orElseThrow(() -> new IllegalStateException(
                            "Order " + orderId + " disappeared before finalization"));

            // Guard: skip if another thread already confirmed or the order was deleted
            if (order.getStatus() != OrderStatus.PENDING) {
                log.info("[Finalizer] Order {} is already in status={}, skipping",
                        orderId, order.getStatus());
                return;
            }

            BigDecimal total = order.getItems().stream()
                    .map(item -> item.getPrice().multiply(BigDecimal.valueOf(item.getQuantity())))
                    .reduce(BigDecimal.ZERO, BigDecimal::add);

            order.setTotalValue(total);
            order.setStatus(OrderStatus.CONFIRMED);

            orderRepository.save(order);

            log.info("[Finalizer] Order {} confirmed. totalValue={}", orderId, total);

        } catch (ObjectOptimisticLockingFailureException ex) {
            // Another transaction committed a conflicting write; log and allow retry
            log.warn("[Finalizer] Optimistic lock conflict for orderId={} — will not retry automatically. " +
                    "Consider a scheduled retry job for PENDING orders.", orderId);
        } catch (Exception ex) {
            log.error("[Finalizer] Failed to finalize orderId={}: {}", orderId, ex.getMessage(), ex);
        }
    }
}
