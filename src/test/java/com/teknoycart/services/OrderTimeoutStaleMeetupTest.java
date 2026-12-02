package com.teknoycart.services;

import com.teknoycart.models.Order;
import com.teknoycart.models.OrderStatus;
import com.teknoycart.repositories.OrderAuditLogRepository;
import com.teknoycart.repositories.OrderRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class OrderTimeoutStaleMeetupTest {

    @Mock
    private OrderRepository orderRepository;

    @Mock
    private OrderAuditLogRepository auditLogRepository;

    @Mock
    private OrderService orderService;

    @InjectMocks
    private OrderTimeoutService timeoutService;

    private Order meetupScheduledAgo(Duration age) {
        Order order = new Order();
        order.setId(UUID.randomUUID());
        order.setStatus(OrderStatus.MEETUP_SCHEDULED);
        order.setHandoffOtp("123456");
        order.setOtpCreatedAt(Instant.now().minus(age));
        return order;
    }

    @Test
    @DisplayName("A meetup booked 30 hours ago for 'Tomorrow' stays scheduled (code is valid for 48h)")
    void tomorrowMeetupIsNotPulledIntoReview() {
        Order order = meetupScheduledAgo(Duration.ofHours(30));
        when(orderRepository.findByStatus(OrderStatus.MEETUP_SCHEDULED)).thenReturn(List.of(order));
        when(orderRepository.findByStatus(OrderStatus.HANDOFF_PENDING)).thenReturn(List.of());
        when(orderRepository.findByStatus(OrderStatus.REFUND_REQUESTED)).thenReturn(List.of());
        when(orderRepository.findCompletedWithoutPayout()).thenReturn(List.of());

        timeoutService.processStuckOrders();

        assertEquals(OrderStatus.MEETUP_SCHEDULED, order.getStatus());
        assertEquals("123456", order.getHandoffOtp());
        verify(orderRepository, never()).save(any());
    }

    @Test
    @DisplayName("A meetup whose 48-hour code has expired moves to NEEDS_REVIEW")
    void expiredMeetupMovesToReview() {
        Order order = meetupScheduledAgo(Duration.ofHours(49));
        when(orderRepository.findByStatus(OrderStatus.MEETUP_SCHEDULED)).thenReturn(List.of(order));
        when(orderRepository.findByStatus(OrderStatus.HANDOFF_PENDING)).thenReturn(List.of());
        when(orderRepository.findByStatus(OrderStatus.REFUND_REQUESTED)).thenReturn(List.of());
        when(orderRepository.findCompletedWithoutPayout()).thenReturn(List.of());

        timeoutService.processStuckOrders();

        assertEquals(OrderStatus.NEEDS_REVIEW, order.getStatus());
        verify(orderRepository).save(order);
    }
}
