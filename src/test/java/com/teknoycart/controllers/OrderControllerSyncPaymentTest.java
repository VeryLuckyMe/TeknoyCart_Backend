package com.teknoycart.controllers;

import com.teknoycart.models.Order;
import com.teknoycart.models.OrderStatus;
import com.teknoycart.security.UserPrincipal;
import com.teknoycart.services.OrderService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class OrderControllerSyncPaymentTest {

    @Mock
    private OrderService orderService;

    @InjectMocks
    private OrderController controller;

    private UUID actorId;
    private UUID orderId;

    @BeforeEach
    void signIn() {
        actorId = UUID.randomUUID();
        orderId = UUID.randomUUID();
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new UserPrincipal(actorId, "someone@cit.edu"), null,
                List.of(new SimpleGrantedAuthority("ROLE_USER"))));
    }

    @AfterEach
    void signOut() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("sync-payment returns 403 to a user who is not the buyer or seller, without the order")
    void outsiderGetsForbiddenNotTheOrder() {
        when(orderService.syncPaymongoPayment(orderId, actorId))
                .thenThrow(new ResponseStatusException(HttpStatus.FORBIDDEN, "Not authorized"));

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> controller.syncPayment(orderId));

        assertEquals(HttpStatus.FORBIDDEN, ex.getStatusCode());
        verify(orderService, never()).getOrder(any());
    }

    @Test
    @DisplayName("sync-payment still returns the latest order when the PayMongo check itself fails")
    void participantStillGetsOrderOnProviderError() {
        Order order = new Order();
        order.setId(orderId);
        order.setStatus(OrderStatus.AWAITING_PAYMENT);
        when(orderService.syncPaymongoPayment(orderId, actorId))
                .thenThrow(new IllegalStateException("PayMongo timeout"));
        when(orderService.getOrder(orderId)).thenReturn(order);

        ResponseEntity<Order> response = controller.syncPayment(orderId);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertSame(order, response.getBody());
    }

    private static <T> T any() {
        return org.mockito.ArgumentMatchers.any();
    }
}
