package com.teknoycart.services;

import com.teknoycart.models.Order;
import com.teknoycart.models.OrderStatus;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.security.Keys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import javax.crypto.Mac;
import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.UUID;

/**
 * Rotating, signed handover QR codes (FR-18 / NFR-07).
 *
 * <p>The buyer's app asks for a fresh token about every 30 seconds and shows
 * it as the QR code. Each token is an HS256 JWT that names the order, carries
 * a random {@code jti}, and expires {@link #TOKEN_TTL} after it is issued, so
 * a screenshot stops working within a minute. The seller's app sends the
 * scanned token to {@link #verifyHandoffQr}, which checks the signature,
 * expiry and order before completing the handover.
 *
 * <p>Tokens are also bound to the order's current handover PIN through an
 * HMAC fingerprint, so rescheduling the meetup (which issues a new PIN)
 * invalidates every QR issued before it. The PIN itself never appears in the
 * token. The 6-digit PIN remains the manual fallback.
 *
 * <p>Signing key: {@code handoff.qr-secret} (env {@code HANDOFF_QR_SECRET})
 * when it is at least 32 bytes; otherwise a random key is generated at
 * startup. A per-boot key is safe here because tokens live for 60 seconds, so
 * a restart only invalidates codes that were about to expire anyway. Set the
 * secret explicitly if the backend ever runs more than one instance.
 */
@Service
public class HandoffQrService {

    private static final Logger log = LoggerFactory.getLogger(HandoffQrService.class);

    /** NFR-07: a handover QR is valid for at most 60 seconds. */
    public static final Duration TOKEN_TTL = Duration.ofSeconds(60);

    static final String TOKEN_TYPE = "handoff_qr";
    private static final String CLAIM_TYPE = "typ";
    private static final String CLAIM_CODE_FINGERPRINT = "cfp";

    private final SecretKey signingKey;
    private final Clock clock;

    @Autowired
    private OrderService orderService;

    @Autowired
    public HandoffQrService(@Value("${handoff.qr-secret:}") String configuredSecret) {
        this(configuredSecret, Clock.systemUTC());
    }

    HandoffQrService(String configuredSecret, Clock clock) {
        this.clock = clock;
        byte[] secret = configuredSecret == null
                ? new byte[0]
                : configuredSecret.getBytes(StandardCharsets.UTF_8);
        if (secret.length < 32) {
            secret = new byte[32];
            new SecureRandom().nextBytes(secret);
            log.info("HANDOFF_QR_SECRET not set; using a per-boot random key for handover QR codes.");
        }
        this.signingKey = Keys.hmacShaKeyFor(secret);
    }

    /** A freshly issued token and the moment it stops being accepted. */
    public record IssuedToken(String token, Instant expiresAt, long ttlSeconds) {}

    /** Issues a QR token for the buyer of a MEETUP_SCHEDULED order. */
    @Transactional(readOnly = true)
    public IssuedToken issueForBuyer(UUID orderId, UUID actorId) {
        Order order = orderService.getOrder(orderId);
        if (order.getBuyerId() == null || !order.getBuyerId().equals(actorId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "Only the buyer can show the handover QR code");
        }
        if (order.getStatus() != OrderStatus.MEETUP_SCHEDULED) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "A handover QR code is only available once the meetup is scheduled");
        }
        orderService.assertHandoffCodeActive(order);
        return issue(order);
    }

    /** Verifies a scanned QR token and completes the handover (seller only). */
    @Transactional
    public Order verifyHandoffQr(UUID orderId, UUID actorId, String token) {
        Order order = orderService.getOrder(orderId);
        orderService.assertHandoffVerifiable(order, actorId);
        verifyToken(token, order);
        return orderService.completeHandoff(order, actorId, "QR_SCAN");
    }

    IssuedToken issue(Order order) {
        Instant now = clock.instant();
        Instant expiresAt = now.plus(TOKEN_TTL);
        String token = Jwts.builder()
                .setSubject(order.getId().toString())
                .setId(UUID.randomUUID().toString())
                .claim(CLAIM_TYPE, TOKEN_TYPE)
                .claim(CLAIM_CODE_FINGERPRINT, codeFingerprint(order))
                .setIssuedAt(Date.from(now))
                .setExpiration(Date.from(expiresAt))
                .signWith(signingKey, SignatureAlgorithm.HS256)
                .compact();
        return new IssuedToken(token, expiresAt, TOKEN_TTL.toSeconds());
    }

    void verifyToken(String token, Order order) {
        if (token == null || token.isBlank()) {
            throw invalid();
        }
        Claims claims;
        try {
            claims = Jwts.parserBuilder()
                    .setSigningKey(signingKey)
                    .setClock(() -> Date.from(clock.instant()))
                    .build()
                    .parseClaimsJws(token.trim())
                    .getBody();
        } catch (ExpiredJwtException e) {
            throw new ResponseStatusException(HttpStatus.GONE,
                    "This QR code has expired. Ask the buyer to show the latest code.");
        } catch (JwtException | IllegalArgumentException e) {
            throw invalid();
        }

        if (!TOKEN_TYPE.equals(claims.get(CLAIM_TYPE, String.class))) {
            throw invalid();
        }
        if (!order.getId().toString().equals(claims.getSubject())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "This QR code belongs to a different order.");
        }
        String fingerprint = claims.get(CLAIM_CODE_FINGERPRINT, String.class);
        if (fingerprint == null || !MessageDigest.isEqual(
                fingerprint.getBytes(StandardCharsets.UTF_8),
                codeFingerprint(order).getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(HttpStatus.GONE,
                    "This QR code is out of date. Ask the buyer to reopen the order.");
        }
    }

    /** HMAC of order id + current PIN, so the token never reveals the PIN. */
    private String codeFingerprint(Order order) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(signingKey);
            byte[] digest = mac.doFinal((order.getId() + ":" + order.getHandoffOtp())
                    .getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }

    private static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "This is not a valid TeknoyCart handover QR code.");
    }
}
