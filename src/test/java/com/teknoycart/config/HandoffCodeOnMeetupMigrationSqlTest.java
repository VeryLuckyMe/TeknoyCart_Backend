package com.teknoycart.config;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.util.StreamUtils;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Guards the V25 migration, which issues a handover code when an order
 * enters MEETUP_SCHEDULED without one (the admin reschedule ruling). The H2
 * unit suite cannot run PostgreSQL triggers, so the script is checked
 * textually.
 */
class HandoffCodeOnMeetupMigrationSqlTest {

    private String sql() throws Exception {
        ClassPathResource resource =
                new ClassPathResource("db/migration_v25_handoff_code_on_meetup.sql");
        assertTrue(resource.exists(), "V25 migration must ship in the backend jar");
        return StreamUtils.copyToString(resource.getInputStream(), StandardCharsets.UTF_8);
    }

    @Test
    void firesOnlyOnEntryIntoMeetupWhenNoNewCodeWasSet() throws Exception {
        String sql = sql();
        assertTrue(sql.contains("NEW.status::TEXT = 'MEETUP_SCHEDULED'"));
        assertTrue(sql.contains("OLD.status::TEXT IS DISTINCT FROM 'MEETUP_SCHEDULED'"),
                "rescheduling an already scheduled meetup must keep its own code");
        assertTrue(sql.contains("NEW.handoff_otp IS NOT DISTINCT FROM OLD.handoff_otp"),
                "RPC and backend paths that set their own code must be left alone");
    }

    @Test
    void issuesAFreshSecureCodeAndResetsTheClock() throws Exception {
        String sql = sql();
        assertTrue(sql.contains("NEW.handoff_otp := (100000 + (('x' || substr(replace(gen_random_uuid()::text"),
                "must use the V19 CSPRNG expression");
        assertFalse(sql.contains("random()"), "random() is not a CSPRNG");
        assertTrue(sql.contains("NEW.otp_created_at := now();"));
        assertTrue(sql.contains("NEW.otp_failed_attempts := 0;"));
    }

    @Test
    void installsAsABeforeStatusUpdateTrigger() throws Exception {
        String sql = sql();
        assertTrue(sql.contains("CREATE OR REPLACE FUNCTION public.orders_issue_handoff_code_on_meetup()"));
        assertTrue(sql.contains("DROP TRIGGER IF EXISTS trg_orders_issue_handoff_code_on_meetup ON public.orders"));
        assertTrue(sql.contains("BEFORE UPDATE OF status ON public.orders"));
        assertTrue(sql.contains(
                "REVOKE ALL ON FUNCTION public.orders_issue_handoff_code_on_meetup() FROM PUBLIC, anon, authenticated"));
    }
}
