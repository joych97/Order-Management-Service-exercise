package com.ordermanagement.dto;

import com.ordermanagement.entity.OrderStatus;
import lombok.Builder;
import lombok.Data;

import java.math.BigDecimal;

@Data
@Builder
public class OrderTotalResponse {

    private Long orderId;
    private OrderStatus status;
    private BigDecimal totalValue;
    private String message;
}
