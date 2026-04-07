package com.ordermanagement.service;

import com.ordermanagement.dto.*;
import com.ordermanagement.entity.Order;
import com.ordermanagement.entity.OrderItem;
import com.ordermanagement.entity.OrderStatus;
import com.ordermanagement.exception.OrderStateException;
import com.ordermanagement.exception.ResourceNotFoundException;
import com.ordermanagement.repository.OrderRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class OrderService {

    private final OrderRepository orderRepository;
    private final OrderFinalizationService orderFinalizationService;

    /**
     * Phase 1 (synchronous): validate, persist PENDING order, return 202.
     * Phase 2 (async): finalization worker computes total and moves to CONFIRMED.
     */
    @Transactional
    public OrderResponse createOrder(CreateOrderRequest request) {
        Instant orderDate = request.getOrderDate() != null
                ? request.getOrderDate()
                : Instant.now();

        Order order = Order.builder()
                .customerId(request.getCustomerId())
                .orderDate(orderDate)
                .status(OrderStatus.PENDING)
                .build();

        for (OrderItemRequest itemReq : request.getItems()) {
            OrderItem item = OrderItem.builder()
                    .order(order)
                    .productName(itemReq.getProductName())
                    .price(itemReq.getPrice())
                    .quantity(itemReq.getQuantity())
                    .build();
            order.getItems().add(item);
        }
        
        Order saved = orderRepository.save(order);
        log.info("Created PENDING order id={} for customerId={}", saved.getId(), saved.getCustomerId());

        // Fire-and-forget: triggers asynchronous finalization in background thread
        orderFinalizationService.finalizeOrder(saved.getId());

        return OrderResponse.from(saved);
    }

    @Transactional(readOnly = true)
    public List<OrderResponse> getOrdersByCustomer(Long customerId) {
        return orderRepository.findByCustomerId(customerId).stream()
                .map(OrderResponse::from)
                .collect(Collectors.toList());
    }

    @Transactional(readOnly = true)
    public OrderResponse getOrder(Long orderId) {
        return OrderResponse.from(findActiveOrderOrThrow(orderId));
    }

    /**
     * Manual status update endpoint (e.g., CONFIRMED → SHIPPED).
     * Uses the bulk UPDATE query for efficiency and bumps the version column
     * to stay coherent with the optimistic locking scheme.
     */
    @Transactional
    public OrderResponse updateOrderStatus(Long orderId, UpdateOrderStatusRequest request) {
        Order order = findActiveOrderOrThrow(orderId);
        validateStatusTransition(order.getStatus(), request.getStatus());

        int updated = orderRepository.updateStatus(orderId, request.getStatus());
        if (updated == 0) {
            throw new ResourceNotFoundException("Order", orderId);
        }

        log.info("Updated order id={} status: {} → {}", orderId, order.getStatus(), request.getStatus());

        // Re-fetch the updated entity to return fresh data
        return OrderResponse.from(findActiveOrderOrThrow(orderId));
    }

    /**
     * Soft-deletes the order by setting deletedAt; the record stays in the DB
     * for audit purposes and is excluded from future queries via @Where.
     */
    @Transactional
    public void deleteOrder(Long orderId) {
        Order order = findActiveOrderOrThrow(orderId);
        order.softDelete();
        orderRepository.save(order);
        log.info("Soft-deleted order id={}", orderId);
    }

    @Transactional(readOnly = true)
    public OrderTotalResponse getOrderTotal(Long orderId) {
        Order order = findActiveOrderOrThrow(orderId);

        if (order.getStatus() == OrderStatus.PENDING) {
            return OrderTotalResponse.builder()
                    .orderId(orderId)
                    .status(order.getStatus())
                    .message("Order is still being processed. Please try again shortly.")
                    .build();
        }

        return OrderTotalResponse.builder()
                .orderId(orderId)
                .status(order.getStatus())
                .totalValue(order.getTotalValue())
                .build();
    }

    private Order findActiveOrderOrThrow(Long orderId) {
        return orderRepository.findById(orderId)
                .orElseThrow(() -> new ResourceNotFoundException("Order", orderId));
    }

    /**
     * Business rule: prevents nonsensical or irreversible transitions.
     * DELIVERED and CANCELLED orders are terminal — they cannot be changed.
     * PENDING orders must go through the async finalization path, not direct update.
     */
    private void validateStatusTransition(OrderStatus current, OrderStatus next) {
        if (current == OrderStatus.DELIVERED || current == OrderStatus.CANCELLED) {
            throw new OrderStateException(
                    "Cannot update a " + current + " order. It is in a terminal state.");
        }
        if (current == OrderStatus.PENDING && next == OrderStatus.SHIPPED) {
            throw new OrderStateException(
                    "Order must be CONFIRMED before it can be SHIPPED.");
        }
        if (current == next) {
            throw new OrderStateException("Order is already in status: " + current);
        }
    }
}
