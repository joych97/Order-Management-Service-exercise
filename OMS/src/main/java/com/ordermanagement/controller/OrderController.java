package com.ordermanagement.controller;

import com.ordermanagement.dto.*;
import com.ordermanagement.service.OrderService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class OrderController {

    private final OrderService orderService;

    /**
     * POST /api/v1/orders
     *
     * Accepts the new order, persists it as PENDING, and immediately returns
     * 202 Accepted while finalization runs in the background.
     */
    @PostMapping("/orders")
    public ResponseEntity<ApiResponse<OrderResponse>> createOrder(
            @Valid @RequestBody CreateOrderRequest request) {
        OrderResponse response = orderService.createOrder(request);
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(ApiResponse.success(
                        "Order received and queued for processing. Current status: PENDING", response));
    }

    /**
     * GET /api/v1/customers/{customerId}/orders
     *
     * Fetches all non-deleted orders for the given customer.
     */
    @GetMapping("/customers/{customerId}/orders")
    public ResponseEntity<ApiResponse<List<OrderResponse>>> getOrdersByCustomer(
            @PathVariable Long customerId) {
        return ResponseEntity.ok(
                ApiResponse.success(orderService.getOrdersByCustomer(customerId)));
    }

    /**
     * GET /api/v1/orders/{orderId}
     */
    @GetMapping("/orders/{orderId}")
    public ResponseEntity<ApiResponse<OrderResponse>> getOrder(@PathVariable Long orderId) {
        return ResponseEntity.ok(ApiResponse.success(orderService.getOrder(orderId)));
    }

    /**
     * PATCH /api/v1/orders/{orderId}/status
     *
     * Manually advances an order's status (e.g., CONFIRMED → SHIPPED).
     * Business rules prevent invalid transitions (see OrderService).
     */
    @PatchMapping("/orders/{orderId}/status")
    public ResponseEntity<ApiResponse<OrderResponse>> updateOrderStatus(
            @PathVariable Long orderId,
            @Valid @RequestBody UpdateOrderStatusRequest request) {
        OrderResponse response = orderService.updateOrderStatus(orderId, request);
        return ResponseEntity.ok(ApiResponse.success("Order status updated successfully", response));
    }

    /**
     * DELETE /api/v1/orders/{orderId}
     *
     * Soft-deletes the order; it remains in the database for audit purposes
     * but disappears from all list/get queries.
     */
    @DeleteMapping("/orders/{orderId}")
    public ResponseEntity<ApiResponse<Void>> deleteOrder(@PathVariable Long orderId) {
        orderService.deleteOrder(orderId);
        return ResponseEntity.ok(ApiResponse.success("Order deleted successfully", null));
    }

    /**
     * GET /api/v1/orders/{orderId}/total
     *
     * Returns the calculated totalValue once the order is CONFIRMED.
     * Returns a 200 with a status message if the order is still PENDING.
     */
    @GetMapping("/orders/{orderId}/total")
    public ResponseEntity<ApiResponse<OrderTotalResponse>> getOrderTotal(
            @PathVariable Long orderId) {
        OrderTotalResponse total = orderService.getOrderTotal(orderId);
        return ResponseEntity.ok(ApiResponse.success(total));
    }
}
