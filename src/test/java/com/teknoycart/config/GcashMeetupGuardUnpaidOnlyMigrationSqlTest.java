package com.teknoycart.config;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.util.StreamUtils;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Guards the V24 migration, which narrows the V23 GCash meetup guard so it
 * blocks only unpaid states. The H2 unit suite cannot run PostgreSQL
 * triggers, so the shipped script is checked textually.
 */
class GcashMeetupGuardUnpaidOnlyMigrationSqlTest {

    private static final String BLOCK_LIST =
            "OLD.status::TEXT IN ('PLACED', 'ACCEPTED', 'AWAITING_PAYMENT', 'PAYMENT_SUBMITTED',";

    private String sql() throws Exception {
        ClassPathResource resource =
                new ClassPathResource("db/migration_v24_gcash_meetup_guard_unpaid_only.sql");
        assertTrue(resource.exists(), "V24 migration must ship in the backend jar");
        return StreamUtils.copyToString(resource.getInputStream(), StandardCharsets.UTF_8);
    }

    @Test
    void stillBlocksUnpaidGcashOrdersFromTheMeetup() throws Exception {
        String sql = sql();
        assertTrue(sql.contains("NEW.status::TEXT = 'MEETUP_SCHEDULED'"));
        assertTrue(sql.contains("COALESCE(NEW.payment_method::TEXT, '') = 'GCASH'"));
        assertTrue(sql.contains(BLOCK_LIST));
        assertTrue(sql.contains("RAISE EXCEPTION 'GCASH_PAYMENT_REQUIRED'"));
    }

    @Test
    void paidAndDisputedStatesAreNotBlocked() throws Exception {
        String sql = sql();
        int start = sql.indexOf(BLOCK_LIST);
        String blockList = sql.substring(start, sql.indexOf(") THEN", start));
        for (String allowed : new String[] {"'ESCROWED'", "'PAYMENT_VERIFIED'", "'NEEDS_REVIEW'",
                "'DISPUTED'", "'MEETUP_SCHEDULED'", "'READY_FOR_PICKUP'"}) {
            assertFalse(blockList.contains(allowed), allowed + " must not be blocked");
        }
    }

    @Test
    void replacesTheV23TriggerInPlace() throws Exception {
        String sql = sql();
        assertTrue(sql.contains("CREATE OR REPLACE FUNCTION public.orders_require_gcash_paid_before_meetup()"));
        assertTrue(sql.contains("DROP TRIGGER IF EXISTS trg_orders_require_gcash_paid_before_meetup ON public.orders"));
        assertTrue(sql.contains("BEFORE UPDATE OF status ON public.orders"));
        assertTrue(sql.contains(
                "REVOKE ALL ON FUNCTION public.orders_require_gcash_paid_before_meetup() FROM PUBLIC, anon, authenticated"));
    }
}
