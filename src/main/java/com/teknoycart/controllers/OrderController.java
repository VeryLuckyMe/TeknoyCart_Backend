package com.teknoycart.controllers;

import com.teknoycart.models.Order;
import com.teknoycart.security.UserPrincipal;
import com.teknoycart.services.HandoffQrService;
import com.teknoycart.services.OrderService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/orders")
public class OrderController {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(OrderController.class);

    @Autowired
    private OrderService orderService;

    @Autowired
    private HandoffQrService handoffQrService;

    private UUID getAuthenticatedUserId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || "anonymousUser".equals(auth.getPrincipal())) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "User is not authenticated");
        }
        UUID userId = null;
        if (auth.getPrincipal() instanceof UserPrincipal) {
            userId = ((UserPrincipal) auth.getPrincipal()).getId();
        }
        if (userId == null) {
            String principal = auth.getName();
            try {
                userId = UUID.fromString(principal);
            } catch (IllegalArgumentException ignored) {}
        }
        if (userId == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid user identifier in security context");
        }
        return userId;
    }

    @PostMapping("/{id}/accept")
    public ResponseEntity<Order> acceptOrder(@PathVariable UUID id) {
        UUID actorId = getAuthenticatedUserId();
        return ResponseEntity.ok(orderService.acceptOrder(id, actorId));
    }

    @PostMapping("/{id}/cancel")
    public ResponseEntity<Order> cancelOrder(@PathVariable UUID id,
            @RequestBody(required = false) Map<String, String> payload) {
        UUID actorId = getAuthenticatedUserId();
        String reason = payload != null ? payload.get("reason") : null;
        return ResponseEntity.ok(orderService.cancelOrder(id, actorId, reason));
    }

    @PostMapping("/{id}/schedule")
    public ResponseEntity<Order> scheduleMeetup(
            @PathVariable UUID id,
            @RequestBody(required = false) Map<String, String> payload) {
        UUID actorId = getAuthenticatedUserId();
        String pickupDay = payload != null ? payload.get("pickup_day") : null;
        String pickupTime = payload != null ? payload.get("pickup_time") : null;
        String pickupLocation = payload != null ? payload.get("pickup_location") : null;
        return ResponseEntity.ok(orderService.scheduleMeetup(id, actorId, pickupDay, pickupTime, pickupLocation));
    }

    @PostMapping("/{id}/verify-handoff")
    public ResponseEntity<Order> verifyHandoff(@PathVariable UUID id, @RequestBody Map<String, String> payload) {
        UUID actorId = getAuthenticatedUserId();
        String otp = payload != null ? payload.get("otp") : null;
        return ResponseEntity.ok(orderService.verifyHandoff(id, actorId, otp));
    }

    /**
     * FR-18 / NFR-07: issues a signed handover QR token for the buyer.
     * The token expires 60 seconds after issue; the app refreshes it about
     * every 30 seconds.
     */
    @GetMapping("/{id}/handoff-qr")
    public ResponseEntity<Map<String, Object>> handoffQr(@PathVariable UUID id) {
        UUID actorId = getAuthenticatedUserId();
        HandoffQrService.IssuedToken issued = handoffQrService.issueForBuyer(id, actorId);
        return ResponseEntity.ok()
                .header("Cache-Control", "no-store")
                .body(Map.of(
                        "token", issued.token(),
                        "expiresAt", issued.expiresAt().toString(),
                        "ttlSeconds", issued.ttlSeconds()));
    }

    /** FR-19: the seller verifies a scanned handover QR token. */
    @PostMapping("/{id}/verify-handoff-qr")
    public ResponseEntity<Order> verifyHandoffQr(@PathVariable UUID id, @RequestBody Map<String, String> payload) {
        UUID actorId = getAuthenticatedUserId();
        String token = payload != null ? payload.get("token") : null;
        return ResponseEntity.ok(handoffQrService.verifyHandoffQr(id, actorId, token));
    }

    @PostMapping("/{id}/confirm-receipt")
    public ResponseEntity<Order> confirmReceipt(@PathVariable UUID id) {
        UUID actorId = getAuthenticatedUserId();
        return ResponseEntity.ok(orderService.confirmReceipt(id, actorId));
    }

    @PostMapping("/{id}/report-no-show")
    public ResponseEntity<Order> reportNoShow(@PathVariable UUID id,
            @RequestBody(required = false) Map<String, String> payload) {
        UUID actorId = getAuthenticatedUserId();
        String reason = payload != null ? payload.get("reason") : null;
        return ResponseEntity.ok(orderService.reportNoShow(id, actorId, reason));
    }

    @PostMapping("/{id}/refund")
    public ResponseEntity<Order> requestRefund(@PathVariable UUID id,
            @RequestBody(required = false) Map<String, String> payload) {
        UUID actorId = getAuthenticatedUserId();
        String reason = payload != null ? payload.get("reason") : null;
        String evidence = payload != null ? payload.get("evidence") : null;
        return ResponseEntity.ok(orderService.requestRefund(id, actorId, reason, evidence));
    }

    @PostMapping("/{id}/approve-return")
    public ResponseEntity<Order> approveReturn(@PathVariable UUID id) {
        UUID actorId = getAuthenticatedUserId();
        return ResponseEntity.ok(orderService.approveReturn(id, actorId));
    }

    @PostMapping("/{id}/decline-return")
    public ResponseEntity<Order> declineReturn(@PathVariable UUID id,
            @RequestBody(required = false) Map<String, String> payload) {
        UUID actorId = getAuthenticatedUserId();
        String reason = payload != null ? payload.get("reason") : null;
        return ResponseEntity.ok(orderService.declineReturn(id, actorId, reason));
    }

    @PostMapping("/{id}/verify-return-handoff")
    public ResponseEntity<Order> verifyReturnHandoff(@PathVariable UUID id,
            @RequestBody Map<String, String> payload) {
        UUID actorId = getAuthenticatedUserId();
        String otp = payload != null ? payload.get("otp") : null;
        String refundReference = payload != null ? payload.get("refund_reference") : null;
        return ResponseEntity.ok(orderService.verifyReturnHandoff(id, actorId, otp, refundReference));
    }

    @PostMapping("/{id}/resolve-dispute")
    public ResponseEntity<Order> resolveDispute(@PathVariable UUID id,
            @RequestBody Map<String, String> payload) {
        UUID actorId = getAuthenticatedUserId();
        String ruling = payload != null ? payload.get("ruling") : null;
        String notes = payload != null ? payload.get("notes") : null;
        return ResponseEntity.ok(orderService.resolveDispute(id, actorId, ruling, notes));
    }

    @PostMapping("/{id}/dispute")
    public ResponseEntity<Order> escalateDispute(@PathVariable UUID id,
            @RequestBody(required = false) Map<String, String> payload) {
        UUID actorId = getAuthenticatedUserId();
        String reason = payload != null ? payload.get("reason") : null;
        return ResponseEntity.ok(orderService.escalateDispute(id, actorId, reason));
    }

    @PostMapping("/{id}/submit-payment")
    public ResponseEntity<Order> submitPayment(@PathVariable UUID id, @RequestBody Map<String, String> payload) {
        UUID actorId = getAuthenticatedUserId();
        String reference = payload != null ? payload.getOrDefault("payment_reference", payload.get("gcash_reference"))
                : null;
        String proofUrl = payload != null ? payload.get("payment_proof_url") : null;
        return ResponseEntity.ok(orderService.submitPayment(id, actorId, reference, proofUrl));
    }

    @PostMapping("/{id}/verify-payment")
    public ResponseEntity<Order> verifyPayment(@PathVariable UUID id) {
        UUID actorId = getAuthenticatedUserId();
        return ResponseEntity.ok(orderService.verifyPayment(id, actorId));
    }

    @PostMapping("/{id}/confirm-refund")
    public ResponseEntity<Order> confirmRefund(@PathVariable UUID id,
            @RequestBody(required = false) Map<String, String> payload) {
        UUID actorId = getAuthenticatedUserId();
        String refundReference = payload != null ? payload.get("refund_reference") : null;
        return ResponseEntity.ok(orderService.confirmRefund(id, actorId, refundReference));
    }

    /**
     * Phase 5: Initiates a GCash checkout session for an ACCEPTED order.
     * Returns the PayMongo-hosted checkout URL and session expiry.
     *
     * <p>If the order is already AWAITING_PAYMENT and the session is not expired,
     * returns the existing URL without creating a new session (idempotent).
     *
     * <p>Request body (optional):
     * <pre>{@code { "success_url": "...", "cancel_url": "..." }}</pre>
     */
    @PostMapping("/{id}/initiate-payment")
    public ResponseEntity<Map<String, Object>> initiatePayment(
            @PathVariable UUID id,
            @RequestBody(required = false) Map<String, String> payload) {
        UUID actorId = getAuthenticatedUserId();
        String successUrl = payload != null && payload.containsKey("success_url") ? payload.get("success_url") :
                "https://teknoycart-backend.onrender.com/api/payments/success?order=" + id;
        String cancelUrl  = payload != null && payload.containsKey("cancel_url") ? payload.get("cancel_url") :
                "https://teknoycart-backend.onrender.com/api/payments/cancel?order=" + id;

        OrderService.InitiatePaymentResult result =
                orderService.initiateGcashPayment(id, actorId, successUrl, cancelUrl);

        Map<String, Object> response = new java.util.LinkedHashMap<>();
        response.put("checkout_url", result.checkoutUrl());
        response.put("checkoutUrl",  result.checkoutUrl());
        response.put("expires_at",   result.expiresAt().toString());
        response.put("expiresAt",    result.expiresAt().toString());
        return ResponseEntity.ok(response);
    }

    /**
     * Active reconciliation: queries PayMongo directly to check if checkout session is paid.
     * Transitions order to ESCROWED if payment is confirmed.
     */
    @PostMapping("/{id}/sync-payment")
    public ResponseEntity<Order> syncPayment(@PathVariable UUID id) {
        UUID actorId = getAuthenticatedUserId();
        try {
            return ResponseEntity.ok(orderService.syncPaymongoPayment(id, actorId));
        } catch (org.springframework.orm.ObjectOptimisticLockingFailureException | jakarta.persistence.OptimisticLockException e) {
            log.info("Optimistic lock conflict during sync-payment for order {} (likely concurrent webhook update). Returning current order.", id);
            return ResponseEntity.ok(orderService.getOrder(id));
        } catch (ResponseStatusException e) {
            // 403 (not the buyer/seller) and 404 must reach the caller; falling
            // through to getOrder() below would hand the order to anyone.
            throw e;
        } catch (Exception e) {
            log.warn("Payment sync notice for order {}: {}. Returning latest order state.", id, e.getMessage());
            return ResponseEntity.ok(orderService.getOrder(id));
        }
    }
}

