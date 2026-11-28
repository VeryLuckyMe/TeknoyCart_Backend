package com.teknoycart.services;

import com.teknoycart.models.Order;
import com.teknoycart.models.OrderAuditLog;
import com.teknoycart.models.OrderStatus;
import com.teknoycart.repositories.OrderAuditLogRepository;
import com.teknoycart.repositories.OrderRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** FR-18 / FR-19 / NFR-07 / TC-18: rotating, signed handover QR codes. */
@DataJpaTest
@Import({OrderService.class, OrderOtpService.class, HandoffQrService.class})
@TestPropertySource(properties = {
    "spring.datasource.url=jdbc:h2:mem:handoffqr;MODE=PostgreSQL;TIME ZONE=UTC",
    "spring.jpa.hibernate.ddl-auto=create-drop",
    "spring.jpa.show-sql=false",
    "spring.jpa.properties.hibernate.jdbc.time_zone=UTC",
    "handoff.qr-secret=" + HandoffQrServiceTest.SECRET
})
class HandoffQrServiceTest {

    static final String SECRET = "test-handoff-qr-secret-with-at-least-32-bytes";
    private static final String PIN = "123456";

    @Autowired private HandoffQrService handoffQrService;
    @Autowired private OrderRepository orderRepository;
    @Autowired private OrderAuditLogRepository auditLogRepository;

    @MockBean private EmailService emailService;
    @MockBean private JdbcTemplate jdbcTemplate;
    @MockBean private PayMongoClient payMongoClient;
    @MockBean private PayoutService payoutService;

    private UUID orderId;
    private UUID sellerId;
    private UUID buyerId;

    @BeforeEach
    void setUp() {
        auditLogRepository.deleteAll();
        orderRepository.deleteAll();
        sellerId = UUID.randomUUID();
        buyerId = UUID.randomUUID();
        orderId = UUID.randomUUID();
        orderRepository.saveAndFlush(scheduledOrder(orderId, PIN));
    }

    private Order scheduledOrder(UUID id, String pin) {
        Order order = new Order();
        order.setId(id);
        order.setSellerId(sellerId);
        order.setBuyerId(buyerId);
        order.setStatus(OrderStatus.MEETUP_SCHEDULED);
        order.setHandoffOtp(pin);
        // Same H2 timezone buffer the OTP lockout test uses.
        order.setOtpCreatedAt(Instant.now().plus(Duration.ofDays(1)));
        order.setOtpFailedAttempts(0);
        return order;
    }

    private String freshToken() {
        return handoffQrService.issueForBuyer(orderId, buyerId).token();
    }

    @Test
    @DisplayName("Buyer's QR token, scanned by the seller, completes the handover as QR_SCAN")
    void buyerTokenVerifiedBySellerCompletesHandoff() {
        HandoffQrService.IssuedToken issued = handoffQrService.issueForBuyer(orderId, buyerId);
        assertEquals(60, issued.ttlSeconds());
        assertTrue(issued.token().split("\\.").length == 3, "token must be a JWT");

        Order result = handoffQrService.verifyHandoffQr(orderId, sellerId, issued.token());

        assertEquals(OrderStatus.HANDOFF_PENDING, result.getStatus());
        assertTrue(result.isSellerHandedOff());
        assertNotNull(result.getHandoffCompletedAt());
        assertNull(result.getHandoffOtp());
        List<OrderAuditLog> logs = auditLogRepository.findAll();
        assertTrue(logs.stream().anyMatch(l -> "QR_SCAN".equals(l.getMethod())));
    }

    @Test
    @DisplayName("Token lifespan is at most 60 seconds")
    void tokenExpiresWithinSixtySeconds() {
        Instant before = Instant.now();
        HandoffQrService.IssuedToken issued = handoffQrService.issueForBuyer(orderId, buyerId);
        assertFalse(issued.expiresAt().isAfter(before.plusSeconds(61)));
    }

    @Test
    @DisplayName("An expired QR (old screenshot) is rejected and the order is unchanged")
    void expiredTokenRejected() {
        Clock twoMinutesAgo = Clock.fixed(Instant.now().minusSeconds(120), ZoneOffset.UTC);
        HandoffQrService pastIssuer = new HandoffQrService(SECRET, twoMinutesAgo);
        String oldToken = pastIssuer.issue(orderRepository.findById(orderId).orElseThrow()).token();

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> handoffQrService.verifyHandoffQr(orderId, sellerId, oldToken));

        assertEquals(HttpStatus.GONE, ex.getStatusCode());
        assertEquals(OrderStatus.MEETUP_SCHEDULED,
                orderRepository.findById(orderId).orElseThrow().getStatus());
    }

    @Test
    @DisplayName("A token signed with a different key is rejected")
    void forgedTokenRejected() {
        HandoffQrService forger = new HandoffQrService(
                "some-other-secret-that-is-also-32-bytes-long", Clock.systemUTC());
        String forged = forger.issue(orderRepository.findById(orderId).orElseThrow()).token();

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> handoffQrService.verifyHandoffQr(orderId, sellerId, forged));
        assertEquals(HttpStatus.BAD_REQUEST, ex.getStatusCode());
    }

    @Test
    @DisplayName("Tampered, blank and plain-PIN payloads are rejected")
    void malformedTokensRejected() {
        String token = freshToken();
        String tampered = token.substring(0, token.length() - 2) + (token.endsWith("A") ? "BB" : "AA");

        for (String bad : new String[] {tampered, "", "   ", PIN, "not.a.jwt"}) {
            ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                    () -> handoffQrService.verifyHandoffQr(orderId, sellerId, bad));
            assertEquals(HttpStatus.BAD_REQUEST, ex.getStatusCode(), "payload: " + bad);
        }
    }

    @Test
    @DisplayName("A QR for one order cannot complete another order")
    void tokenForOtherOrderRejected() {
        UUID otherId = UUID.randomUUID();
        orderRepository.saveAndFlush(scheduledOrder(otherId, "654321"));
        String otherToken = handoffQrService.issueForBuyer(otherId, buyerId).token();

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> handoffQrService.verifyHandoffQr(orderId, sellerId, otherToken));
        assertEquals(HttpStatus.BAD_REQUEST, ex.getStatusCode());
    }

    @Test
    @DisplayName("Rescheduling (new PIN) invalidates QR codes issued before it")
    void newPinInvalidatesOldTokens() {
        String token = freshToken();
        Order order = orderRepository.findById(orderId).orElseThrow();
        order.setHandoffOtp("777777");
        orderRepository.saveAndFlush(order);

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> handoffQrService.verifyHandoffQr(orderId, sellerId, token));
        assertEquals(HttpStatus.GONE, ex.getStatusCode());
    }

    @Test
    @DisplayName("A used QR cannot be replayed after the handover")
    void tokenCannotBeReplayed() {
        String token = freshToken();
        handoffQrService.verifyHandoffQr(orderId, sellerId, token);

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> handoffQrService.verifyHandoffQr(orderId, sellerId, token));
        assertEquals(HttpStatus.CONFLICT, ex.getStatusCode());
    }

    @Test
    @DisplayName("Only the buyer can get a QR, and only the seller can verify one")
    void rolesEnforced() {
        ResponseStatusException sellerIssue = assertThrows(ResponseStatusException.class,
                () -> handoffQrService.issueForBuyer(orderId, sellerId));
        assertEquals(HttpStatus.FORBIDDEN, sellerIssue.getStatusCode());

        String token = freshToken();
        ResponseStatusException buyerVerify = assertThrows(ResponseStatusException.class,
                () -> handoffQrService.verifyHandoffQr(orderId, buyerId, token));
        assertEquals(HttpStatus.FORBIDDEN, buyerVerify.getStatusCode());
    }

    @Test
    @DisplayName("No QR is issued before the meetup is scheduled")
    void noTokenBeforeMeetupScheduled() {
        Order order = orderRepository.findById(orderId).orElseThrow();
        order.setStatus(OrderStatus.ESCROWED);
        orderRepository.saveAndFlush(order);

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> handoffQrService.issueForBuyer(orderId, buyerId));
        assertEquals(HttpStatus.CONFLICT, ex.getStatusCode());
    }

    @Test
    @DisplayName("The token never contains the 6-digit PIN")
    void tokenDoesNotLeakPin() {
        String[] parts = freshToken().split("\\.");
        String payload = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
        assertFalse(payload.contains(PIN), payload);
        assertTrue(payload.contains(orderId.toString()));
    }
}
