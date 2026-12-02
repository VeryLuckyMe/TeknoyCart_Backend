package com.teknoycart.config;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.util.StreamUtils;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Guards the V26 migration: refunded orders no longer block account deletion,
 * while orders with unresolved money still do. The H2 unit suite cannot run
 * PL/pgSQL, so the script is checked textually.
 */
class DeleteAccountRefundedOrdersMigrationSqlTest {

    private String sql() throws Exception {
        ClassPathResource resource =
                new ClassPathResource("db/migration_v26_delete_account_refunded_orders.sql");
        assertTrue(resource.exists(), "V26 migration must ship in the backend jar");
        return StreamUtils.copyToString(resource.getInputStream(), StandardCharsets.UTF_8);
    }

    private String finishedList(String sql) {
        int start = sql.indexOf("status::TEXT NOT IN (");
        assertTrue(start >= 0, "the guard must compare status as text");
        return sql.substring(start, sql.indexOf(");", start));
    }

    @Test
    void refundedOrdersCountAsFinished() throws Exception {
        String list = finishedList(sql());
        for (String s : new String[] {"'COMPLETED'", "'CANCELLED'", "'REJECTED'",
                "'RETURN_COMPLETED'", "'REFUND_COMPLETED'", "'REFUNDED'"}) {
            assertTrue(list.contains(s), s + " must not block deletion");
        }
    }

    @Test
    void ordersWithUnresolvedMoneyStillBlock() throws Exception {
        String list = finishedList(sql());
        for (String s : new String[] {"'REFUND_PENDING'", "'REFUND_REQUESTED'", "'DISPUTED'",
                "'NEEDS_REVIEW'", "'ESCROWED'", "'MEETUP_SCHEDULED'"}) {
            assertFalse(list.contains(s), s + " must still block deletion");
        }
        assertTrue(sql().contains("RAISE EXCEPTION 'CANNOT_DELETE_ACTIVE_ORDERS"),
                "the app matches this error code to show its message");
    }

    @Test
    void keepsTheV14SafetyStepsAndPrivileges() throws Exception {
        String sql = sql();
        assertTrue(sql.contains("CREATE OR REPLACE FUNCTION public.delete_user_account()"));
        assertTrue(sql.contains("SECURITY DEFINER"));
        assertTrue(sql.contains("SET requested_by = NULL"));
        assertTrue(sql.contains("SET reviewed_by = NULL"));
        assertTrue(sql.contains("REVOKE ALL ON FUNCTION public.delete_user_account() FROM PUBLIC, anon;"));
        assertTrue(sql.contains("GRANT EXECUTE ON FUNCTION public.delete_user_account() TO authenticated, service_role;"));
    }
}
