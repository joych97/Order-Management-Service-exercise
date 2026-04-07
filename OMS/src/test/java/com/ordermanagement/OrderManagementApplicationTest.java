package com.ordermanagement;

import com.ordermanagement.dto.CreateOrderRequest;
import com.ordermanagement.dto.OrderItemRequest;
import com.ordermanagement.dto.OrderResponse;
import com.ordermanagement.entity.OrderStatus;
import com.ordermanagement.repository.OrderRepository;
import com.ordermanagement.service.OrderService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class OrderManagementApplicationTest {

    @Autowired
    private OrderService orderService;

    @Autowired
    private OrderRepository orderRepository;

    @Test
    void contextLoads() {
        // Verifies Spring context starts up cleanly
    }

    @Test
    void createOrderShouldStartPendingThenConfirm() throws InterruptedException {
        OrderItemRequest item = new OrderItemRequest();
        item.setProductName("Laptop");
        item.setPrice(new BigDecimal("999.99"));
        item.setQuantity(2);

        CreateOrderRequest orderReq = new CreateOrderRequest();
        orderReq.setCustomerId(1L);
        orderReq.setItems(List.of(item));

        // Act
        OrderResponse pending = orderService.createOrder(orderReq);

        // Initial response must be PENDING with no totalValue
        assertThat(pending.getStatus()).isEqualTo(OrderStatus.PENDING);
        assertThat(pending.getTotalValue()).isNull();

        // Wait for the background finalizer to complete (up to 5 seconds)
        long deadline = System.currentTimeMillis() + 5000;
        OrderStatus finalStatus = OrderStatus.PENDING;
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(200);
            finalStatus = orderService.getOrder(pending.getId()).getStatus();
            if (finalStatus == OrderStatus.CONFIRMED) break;
        }

        // Assert finalized
        OrderResponse confirmed = orderService.getOrder(pending.getId());
        assertThat(confirmed.getStatus()).isEqualTo(OrderStatus.CONFIRMED);
        assertThat(confirmed.getTotalValue()).isEqualByComparingTo(new BigDecimal("1999.98"));
    }

    @Test
    void concurrentOrderCreationShouldNotCorruptData() throws InterruptedException {
        int threadCount = 10;
        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        CountDownLatch latch = new CountDownLatch(threadCount);
        List<Long> createdOrderIds = new ArrayList<>();

        // Act — submit 10 orders concurrently for the same customer
        for (int i = 0; i < threadCount; i++) {
            final int idx = i;
            executor.submit(() -> {
                try {
                    OrderItemRequest item = new OrderItemRequest();
                    item.setProductName("Item-" + idx);
                    item.setPrice(BigDecimal.valueOf(10.0 + idx));
                    item.setQuantity(1);

                    CreateOrderRequest req = new CreateOrderRequest();
                    req.setCustomerId(2L);
                    req.setItems(List.of(item));

                    OrderResponse order = orderService.createOrder(req);
                    synchronized (createdOrderIds) {
                        createdOrderIds.add(order.getId());
                    }
                } finally {
                    latch.countDown();
                }
            });
        }

        latch.await(10, TimeUnit.SECONDS);
        executor.shutdown();

        // Allow finalizer threads to complete
        Thread.sleep(3000);

        // Assert — all orders must be CONFIRMED with correct totals, no duplicates
        assertThat(createdOrderIds).hasSize(threadCount);
        for (Long orderId : createdOrderIds) {
            OrderResponse order = orderService.getOrder(orderId);
            assertThat(order.getStatus()).isEqualTo(OrderStatus.CONFIRMED);
            assertThat(order.getTotalValue()).isNotNull().isPositive();
        }
    }
}
