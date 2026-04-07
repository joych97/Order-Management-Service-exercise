package com.ordermanagement.exception;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ResponseStatus;

@ResponseStatus(HttpStatus.CONFLICT)
public class OrderStateException extends RuntimeException {

    public OrderStateException(String message) {
        super(message);
    }
}
