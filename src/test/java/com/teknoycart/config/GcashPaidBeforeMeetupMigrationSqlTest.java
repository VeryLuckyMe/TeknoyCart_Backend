package com.teknoycart.config;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.util.StreamUtils;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Guards the invariants of the V23 migration. The trigger targets Supabase
 * PostgreSQL, which the H2 unit suite cannot execute, so the shipped script is
 * checked textually.
 */
class GcashPaidBeforeMeetupMigrationSqlTest {

    private String sql() throws Exception {
        ClassPathResource resource =
                new ClassPathResource("db/migration_v23_gcash_paid_before_meetup.sql");
        assertTrue(resource.exists(), "V23 migration must ship in the backend jar");
        return StreamUtils.copyToString(resource.getInputStream(), StandardCharsets.UTF_8);
    }

    @Test
    void guardsEveryStatusUpdateOnOrdersNotJustOneFunction() throws Exception {
        String sql = sql();
        assertTrue(sql.contains("BEFORE UPDATE OF status ON public.orders"));
        assertTrue(sql.contains("RAISE EXCEPTION 'GCASH_PAYMENT_REQUIRED'"));
    }

    @Test
    void onlyGcashOrdersEnteringTheMeetupAreChecked() throws Exception {
        String sql = sql();
        assertTrue(sql.contains("NEW.status::TEXT = 'MEETUP_SCHEDULED'"));
        assertTrue(sql.contains("OLD.status::TEXT IS DISTINCT FROM 'MEETUP_SCHEDULED'"));
        assertTrue(sql.contains("COALESCE(NEW.payment_method::TEXT, '') = 'GCASH'"));
    }

    @Test
    void paidStatesAreAllowedButUnpaidOnesAreNot() throws Exception {
        String sql = sql();
        String allowList = "OLD.status::TEXT NOT IN ('ESCROWED', 'PAYMENT_VERIFIED', 'NEEDS_REVIEW', 'READY_FOR_PICKUP')";
        assertTrue(sql.contains(allowList));
        assertFalse(allowList.contains("'ACCEPTED'"));
        assertFalse(allowList.contains("'AWAITING_PAYMENT'"));
        assertFalse(allowList.contains("'PAYMENT_SUBMITTED'"));
    }

    @Test
    void triggerFunctionIsNotCallableByClients() throws Exception {
        assertTrue(sql().contains(
                "REVOKE ALL ON FUNCTION public.orders_require_gcash_paid_before_meetup() FROM PUBLIC, anon, authenticated"));
    }
}
