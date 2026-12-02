package com.teknoycart.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.util.StreamUtils;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class DatabaseMigrationRunner implements CommandLineRunner, HealthIndicator {

    private static final Logger logger = LoggerFactory.getLogger(DatabaseMigrationRunner.class);
    private final Map<String, String> failedMigrations = new ConcurrentHashMap<>();

    private static final String RLS_MIGRATION_VERSION = "V2__comprehensive_rls_lockdown";
    private static final String LIFECYCLE_MIGRATION_VERSION = "V3__order_lifecycle_and_verification";
    private static final String ACCEPT_ORDER_FIX_VERSION = "V4__accept_order_fix_and_paymongo";
    private static final String STATUS_RESILIENCE_VERSION = "V5__order_status_and_audit_resilience";
    private static final String NOTIFICATIONS_MIGRATION_VERSION = "V7__notifications_admin_fanout_and_verify_procedure";
    private static final String P6_HARDENING_VERSION = "V8__admin_backdoor_hardening";
    private static final String P0_SECURITY_VERSION = "V10__p0_security_hardening";
    private static final String REVIEW_NOTIFICATIONS_VERSION = "V11__review_notifications";
    private static final String SELLER_CANCEL_VERSION = "V12__seller_cancel_hardening";
    private static final String ADMIN_DISPUTE_VERSION = "V13__admin_dispute_and_order_access";
    private static final String DELETE_ACCOUNT_FIX_VERSION = "V14__delete_account_fix";
    private static final String STORE_PROFILES_GRANTS_VERSION = "V15__store_profiles_grants";
    private static final String CASCADE_PRODUCT_REVIEWS_VERSION = "V16__cascade_product_reviews";
    private static final String CHECKOUT_IDEMPOTENCY_VERSION = "V17__checkout_idempotency";
    private static final String PAYMENT_EXCEPTIONS_VERSION = "V18__payment_exceptions";
    private static final String ADMIN_EXCEPTIONS_SECURE_OTP_VERSION = "V19__admin_payment_exceptions_and_secure_otp";
    private static final String NEGOTIATED_DEALS_VERSION = "V20__negotiated_deals";
    private static final String GCASH_GUARD_ORDER_BADGES_VERSION = "V21__gcash_guard_and_order_badges";
    private static final String PLAIN_NOTIFICATION_TITLES_VERSION = "V22__plain_notification_titles";
    private static final String GCASH_PAID_BEFORE_MEETUP_VERSION = "V23__gcash_paid_before_meetup";
    private static final String GCASH_MEETUP_GUARD_UNPAID_ONLY_VERSION = "V24__gcash_meetup_guard_unpaid_only";
    private static final String HANDOFF_CODE_ON_MEETUP_VERSION = "V25__handoff_code_on_meetup";
    private static final String DELETE_ACCOUNT_REFUNDED_VERSION = "V26__delete_account_refunded_orders";

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Override
    public void run(String... args) {
        try {
            jdbcTemplate.execute(
                "CREATE TABLE IF NOT EXISTS public.schema_migrations (" +
                "    version VARCHAR(255) PRIMARY KEY," +
                "    applied_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP" +
                ");" +
                "ALTER TABLE public.schema_migrations ENABLE ROW LEVEL SECURITY;" +
                "REVOKE ALL ON public.schema_migrations FROM anon, authenticated;"
            );
        } catch (Exception e) {
            logger.warn("Could not create schema_migrations table: {}", e.getMessage());
        }

        // Direct DDL safety fixes executed on every boot:
        try {
            // 1. Ensure status column on orders is VARCHAR, not bound by legacy DEFAULT or enum
            jdbcTemplate.execute(
                "DO $$ " +
                "BEGIN " +
                "    ALTER TABLE public.orders ALTER COLUMN status DROP DEFAULT; " +
                "    ALTER TABLE public.orders ALTER COLUMN status TYPE VARCHAR(50) USING status::TEXT; " +
                "    ALTER TABLE public.orders ALTER COLUMN status SET DEFAULT 'PLACED'; " +
                "EXCEPTION WHEN OTHERS THEN " +
                "    NULL; " +
                "END $$;"
            );
            // 2. Drop any legacy check constraints on status
            jdbcTemplate.execute(
                "DO $$ " +
                "DECLARE r RECORD; " +
                "BEGIN " +
                "    FOR r IN ( " +
                "        SELECT conname FROM pg_constraint " +
                "        WHERE conrelid = 'public.orders'::regclass AND contype = 'c' " +
                "          AND pg_get_constraintdef(oid) LIKE '%status%' " +
                "    ) LOOP " +
                "        EXECUTE 'ALTER TABLE public.orders DROP CONSTRAINT IF EXISTS ' || quote_ident(r.conname); " +
                "    END LOOP; " +
                "END $$;"
            );
            // 3. Drop foreign key constraint on actor_id in order_audit_logs and widen method to TEXT
            jdbcTemplate.execute("ALTER TABLE public.order_audit_logs DROP CONSTRAINT IF EXISTS order_audit_logs_actor_id_fkey;");
            jdbcTemplate.execute("ALTER TABLE public.order_audit_logs ALTER COLUMN method TYPE TEXT;");
            jdbcTemplate.execute("ALTER TABLE public.order_audit_logs ALTER COLUMN previous_status TYPE VARCHAR(100);");
            jdbcTemplate.execute("ALTER TABLE public.order_audit_logs ALTER COLUMN new_status TYPE VARCHAR(100);");
            // 4. Ensure PayMongo GCash checkout columns exist
            jdbcTemplate.execute(
                "ALTER TABLE public.orders " +
                "ADD COLUMN IF NOT EXISTS payment_method TEXT, " +
                "ADD COLUMN IF NOT EXISTS paymongo_checkout_session_id TEXT, " +
                "ADD COLUMN IF NOT EXISTS paymongo_checkout_url TEXT, " +
                "ADD COLUMN IF NOT EXISTS payment_expires_at TIMESTAMPTZ, " +
                "ADD COLUMN IF NOT EXISTS amount_centavos BIGINT, " +
                "ADD COLUMN IF NOT EXISTS payout_released BOOLEAN NOT NULL DEFAULT false, " +
                "ADD COLUMN IF NOT EXISTS pickup_location VARCHAR(255), " +
                "ADD COLUMN IF NOT EXISTS pickup_day VARCHAR(50), " +
                "ADD COLUMN IF NOT EXISTS pickup_time VARCHAR(50);"
            );
            // 5. Ensure version column has DEFAULT 0
            jdbcTemplate.execute(
                "DO $$ " +
                "BEGIN " +
                "    IF EXISTS ( " +
                "        SELECT 1 FROM information_schema.columns " +
                "        WHERE table_schema = 'public' AND table_name = 'orders' AND column_name = 'version' " +
                "    ) THEN " +
                "        ALTER TABLE public.orders ALTER COLUMN version SET DEFAULT 0; " +
                "        UPDATE public.orders SET version = 0 WHERE version IS NULL; " +
                "    ELSE " +
                "        ALTER TABLE public.orders ADD COLUMN version BIGINT DEFAULT 0; " +
                "    END IF; " +
                "END $$;"
            );
            // 6. Keep the public storefront policy, but never grant table-level
            // SELECT here. W1 owns the safe column-level SELECT grants; a
            // table-level grant would re-expose contact_number on every boot.
            try {
                jdbcTemplate.execute("DO $$ BEGIN " +
                    "DROP POLICY IF EXISTS \"store_profiles_select_public\" ON public.store_profiles; " +
                    "CREATE POLICY \"store_profiles_select_public\" ON public.store_profiles FOR SELECT TO public USING (true); " +
                    "EXCEPTION WHEN OTHERS THEN NULL; END $$;");
            } catch (Exception e) {
                logger.warn("Could not ensure store_profiles public policy: {}", e.getMessage());
            }
        } catch (Exception e) {
            logger.warn("Pre-boot database schema resilience fix: {}", e.getMessage());
        }

        applyRlsMigration();
        applyLifecycleMigration();
        applyAcceptOrderFixMigration();
        applyStatusResilienceMigration();
        applyNotificationsMigration();
        applyP6HardeningMigration();
        applyP0SecurityMigration();
        applyReviewNotificationsMigration();
        applySellerCancelMigration();
        applyAdminDisputeMigration();
        applyDeleteAccountFixMigration();
        applyStoreProfilesGrantsMigration();
        applyCascadeProductReviewsMigration();
        applyCheckoutIdempotencyMigration();
        applyVersionedScript(PAYMENT_EXCEPTIONS_VERSION, "db/migration_v18_payment_exceptions.sql");
        applyVersionedScript(ADMIN_EXCEPTIONS_SECURE_OTP_VERSION,
                "db/migration_v19_admin_payment_exceptions_and_secure_otp.sql");
        applyVersionedScript(NEGOTIATED_DEALS_VERSION,
                "db/migration_v20_negotiated_deals.sql");
        applyVersionedScript(GCASH_GUARD_ORDER_BADGES_VERSION,
                "db/migration_v21_gcash_guard_and_order_badges.sql");
        applyVersionedScript(PLAIN_NOTIFICATION_TITLES_VERSION,
                "db/migration_v22_plain_notification_titles.sql");
        applyVersionedScript(GCASH_PAID_BEFORE_MEETUP_VERSION,
                "db/migration_v23_gcash_paid_before_meetup.sql");
        applyVersionedScript(GCASH_MEETUP_GUARD_UNPAID_ONLY_VERSION,
                "db/migration_v24_gcash_meetup_guard_unpaid_only.sql");
        applyVersionedScript(HANDOFF_CODE_ON_MEETUP_VERSION,
                "db/migration_v25_handoff_code_on_meetup.sql");
        applyVersionedScript(DELETE_ACCOUNT_REFUNDED_VERSION,
                "db/migration_v26_delete_account_refunded_orders.sql");
    }

    private void applyRlsMigration() {
        try {
            Integer count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM public.schema_migrations WHERE version = ?",
                Integer.class,
                RLS_MIGRATION_VERSION
            );

            if (count != null && count > 0) {
                logger.info("Comprehensive RLS policies [{}] are already applied. Skipping DDL on boot.", RLS_MIGRATION_VERSION);
                return;
            }

            logger.info("Applying Comprehensive Row Level Security (RLS) policies [{}]...", RLS_MIGRATION_VERSION);
            ClassPathResource resource = new ClassPathResource("db/comprehensive_rls_policies.sql");
            if (resource.exists()) {
                String rlsSql = StreamUtils.copyToString(resource.getInputStream(), StandardCharsets.UTF_8);
                jdbcTemplate.execute(rlsSql);
                jdbcTemplate.update(
                    "INSERT INTO public.schema_migrations (version) VALUES (?) ON CONFLICT (version) DO NOTHING;",
                    RLS_MIGRATION_VERSION
                );
                logger.info("Successfully applied Comprehensive Row Level Security (RLS) policies to all tables.");
            } else {
                logger.warn("RLS migration script not found in classpath: db/comprehensive_rls_policies.sql");
            }
        } catch (Exception e) {
            logger.error("Failed to apply Comprehensive RLS policies: {}", e.getMessage(), e);
        }
    }

    private void applyLifecycleMigration() {
        try {
            Integer count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM public.schema_migrations WHERE version = ?",
                Integer.class,
                LIFECYCLE_MIGRATION_VERSION
            );

            if (count != null && count > 0) {
                logger.info("Order lifecycle migration [{}] is already applied. Skipping DDL on boot.", LIFECYCLE_MIGRATION_VERSION);
                return;
            }

            logger.info("Applying Order Lifecycle & Verification migration [{}]...", LIFECYCLE_MIGRATION_VERSION);
            ClassPathResource resource = new ClassPathResource("db/migration_order_lifecycle.sql");
            if (resource.exists()) {
                String lifecycleSql = StreamUtils.copyToString(resource.getInputStream(), StandardCharsets.UTF_8);
                jdbcTemplate.execute(lifecycleSql);
                jdbcTemplate.update(
                    "INSERT INTO public.schema_migrations (version) VALUES (?) ON CONFLICT (version) DO NOTHING;",
                    LIFECYCLE_MIGRATION_VERSION
                );
                logger.info("Successfully applied Order Lifecycle & Verification migration to database.");
            } else {
                logger.warn("Lifecycle migration script not found in classpath: db/migration_order_lifecycle.sql");
            }
        } catch (Exception e) {
            logger.error("Failed to apply Order Lifecycle migration: {}", e.getMessage(), e);
        }
    }

    private void applyAcceptOrderFixMigration() {
        try {
            Integer count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM public.schema_migrations WHERE version = ?",
                Integer.class,
                ACCEPT_ORDER_FIX_VERSION
            );

            if (count != null && count > 0) {
                logger.info("Accept order fix migration [{}] is already applied. Skipping DDL on boot.", ACCEPT_ORDER_FIX_VERSION);
                return;
            }

            logger.info("Applying Accept Order Fix & PayMongo migration [{}]...", ACCEPT_ORDER_FIX_VERSION);
            ClassPathResource resource = new ClassPathResource("db/migration_accept_order_fix.sql");
            if (resource.exists()) {
                String acceptFixSql = StreamUtils.copyToString(resource.getInputStream(), StandardCharsets.UTF_8);
                jdbcTemplate.execute(acceptFixSql);
                jdbcTemplate.update(
                    "INSERT INTO public.schema_migrations (version) VALUES (?) ON CONFLICT (version) DO NOTHING;",
                    ACCEPT_ORDER_FIX_VERSION
                );
                logger.info("Successfully applied Accept Order Fix & PayMongo migration to database.");
            } else {
                logger.warn("Accept order fix migration script not found in classpath: db/migration_accept_order_fix.sql");
            }
        } catch (Exception e) {
            logger.error("Failed to apply Accept Order Fix migration: {}", e.getMessage(), e);
        }
    }

    private void applyStatusResilienceMigration() {
        try {
            Integer count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM public.schema_migrations WHERE version = ?",
                Integer.class,
                STATUS_RESILIENCE_VERSION
            );

            if (count != null && count > 0) {
                logger.info("Order status resilience migration [{}] is already applied. Skipping DDL on boot.", STATUS_RESILIENCE_VERSION);
                return;
            }

            logger.info("Applying Order Status & Audit Resilience migration [{}]...", STATUS_RESILIENCE_VERSION);
            ClassPathResource resource = new ClassPathResource("db/migration_order_status_resilience.sql");
            if (resource.exists()) {
                String resilienceSql = StreamUtils.copyToString(resource.getInputStream(), StandardCharsets.UTF_8);
                jdbcTemplate.execute(resilienceSql);
                jdbcTemplate.update(
                    "INSERT INTO public.schema_migrations (version) VALUES (?) ON CONFLICT (version) DO NOTHING;",
                    STATUS_RESILIENCE_VERSION
                );
                logger.info("Successfully applied Order Status & Audit Resilience migration to database.");
            } else {
                logger.warn("Resilience migration script not found in classpath: db/migration_order_status_resilience.sql");
            }
        } catch (Exception e) {
            logger.error("Failed to apply Order Status Resilience migration: {}", e.getMessage(), e);
        }
    }

    private void applyNotificationsMigration() {
        try {
            Integer count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM public.schema_migrations WHERE version = ?",
                Integer.class,
                NOTIFICATIONS_MIGRATION_VERSION
            );

            if (count != null && count > 0) {
                logger.info("Notifications & KYC admin notification migration [{}] is already applied. Skipping DDL on boot.", NOTIFICATIONS_MIGRATION_VERSION);
                return;
            }

            logger.info("Applying In-App Notification Center & KYC Admin Fan-out migration [{}]...", NOTIFICATIONS_MIGRATION_VERSION);
            ClassPathResource resource = new ClassPathResource("db/migration_notifications.sql");
            if (resource.exists()) {
                String notificationsSql = StreamUtils.copyToString(resource.getInputStream(), StandardCharsets.UTF_8);
                jdbcTemplate.execute(notificationsSql);
                jdbcTemplate.update(
                    "INSERT INTO public.schema_migrations (version) VALUES (?) ON CONFLICT (version) DO NOTHING;",
                    NOTIFICATIONS_MIGRATION_VERSION
                );
                logger.info("Successfully applied In-App Notification Center & KYC Admin Fan-out migration to database.");
            } else {
                logger.warn("Notifications migration script not found in classpath: db/migration_notifications.sql");
            }
        } catch (Exception e) {
            logger.error("Failed to apply In-App Notification Center & KYC Admin Fan-out migration: {}", e.getMessage(), e);
        }
    }

    private void applyP6HardeningMigration() {
        try {
            Integer count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM public.schema_migrations WHERE version = ?",
                Integer.class,
                P6_HARDENING_VERSION
            );

            if (count != null && count > 0) {
                logger.info("P6 admin backdoor hardening migration [{}] is already applied. Skipping DDL on boot.", P6_HARDENING_VERSION);
                return;
            }

            logger.info("Applying P6 admin backdoor & KYC self-approval hardening migration [{}]...", P6_HARDENING_VERSION);
            ClassPathResource resource = new ClassPathResource("db/migration_p6_admin_backdoor_hardening.sql");
            if (resource.exists()) {
                String p6Sql = StreamUtils.copyToString(resource.getInputStream(), StandardCharsets.UTF_8);
                jdbcTemplate.execute(p6Sql);
                jdbcTemplate.update(
                    "INSERT INTO public.schema_migrations (version) VALUES (?) ON CONFLICT (version) DO NOTHING;",
                    P6_HARDENING_VERSION
                );
                logger.info("Successfully applied P6 admin backdoor & KYC self-approval hardening migration to database.");
            } else {
                logger.warn("P6 hardening migration script not found in classpath: db/migration_p6_admin_backdoor_hardening.sql");
            }
        } catch (Exception e) {
            logger.error("Failed to apply P6 admin backdoor hardening migration: {}", e.getMessage(), e);
        }
    }

    private void applyP0SecurityMigration() {
        try {
            Integer count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM public.schema_migrations WHERE version = ?",
                Integer.class,
                P0_SECURITY_VERSION
            );

            if (count != null && count > 0) {
                logger.info("P0 security hardening migration [{}] is already applied. Skipping DDL on boot.", P0_SECURITY_VERSION);
                return;
            }

            logger.info("Applying P0 order and marketplace integrity migration [{}]...", P0_SECURITY_VERSION);
            ClassPathResource resource = new ClassPathResource("db/migration_p0_security_hardening.sql");
            if (resource.exists()) {
                String p0Sql = StreamUtils.copyToString(resource.getInputStream(), StandardCharsets.UTF_8);
                jdbcTemplate.execute(p0Sql);
                jdbcTemplate.update(
                    "INSERT INTO public.schema_migrations (version) VALUES (?) ON CONFLICT (version) DO NOTHING;",
                    P0_SECURITY_VERSION
                );
                logger.info("Successfully applied P0 order and marketplace integrity migration to database.");
            } else {
                logger.warn("P0 security migration script not found in classpath: db/migration_p0_security_hardening.sql");
            }
        } catch (Exception e) {
            if (isPostgresDatabase()) {
                // Fail closed: booting with client-writable orders or exposed OTPs is
                // worse than a failed start. The script is idempotent, so a restart retries.
                throw new IllegalStateException(
                        "P0 security hardening failed to apply; refusing to start with order/OTP protections missing.", e);
            }
            logger.warn("P0 security migration skipped on non-PostgreSQL datasource: {}", e.getMessage());
        }
    }

    private void applyReviewNotificationsMigration() {
        try {
            Integer count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM public.schema_migrations WHERE version = ?",
                Integer.class,
                REVIEW_NOTIFICATIONS_VERSION
            );

            if (count != null && count > 0) {
                logger.info("Seller review notification migration [{}] is already applied. Skipping DDL on boot.", REVIEW_NOTIFICATIONS_VERSION);
                return;
            }

            logger.info("Applying seller review notification migration [{}]...", REVIEW_NOTIFICATIONS_VERSION);
            ClassPathResource resource = new ClassPathResource("db/migration_review_notifications.sql");
            if (resource.exists()) {
                String reviewNotificationSql = StreamUtils.copyToString(resource.getInputStream(), StandardCharsets.UTF_8);
                jdbcTemplate.execute(reviewNotificationSql);
                jdbcTemplate.update(
                    "INSERT INTO public.schema_migrations (version) VALUES (?) ON CONFLICT (version) DO NOTHING;",
                    REVIEW_NOTIFICATIONS_VERSION
                );
                logger.info("Successfully applied seller review notification migration to database.");
            } else {
                logger.warn("Seller review notification migration script not found in classpath: db/migration_review_notifications.sql");
            }
        } catch (Exception e) {
            // Non-critical feature: never prevent the backend from booting if the
            // trigger cannot be installed. The script is idempotent, so a restart retries.
            logger.error("Failed to apply seller review notification migration: {}", e.getMessage(), e);
        }
    }

    private void applySellerCancelMigration() {
        try {
            Integer count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM public.schema_migrations WHERE version = ?",
                Integer.class,
                SELLER_CANCEL_VERSION
            );

            if (count != null && count > 0) {
                logger.info("Seller cancellation hardening migration [{}] is already applied. Skipping DDL on boot.", SELLER_CANCEL_VERSION);
                return;
            }

            logger.info("Applying seller cancellation hardening migration [{}]...", SELLER_CANCEL_VERSION);
            ClassPathResource resource = new ClassPathResource("db/migration_v12_seller_cancel.sql");
            if (resource.exists()) {
                String sellerCancelSql = StreamUtils.copyToString(resource.getInputStream(), StandardCharsets.UTF_8);
                jdbcTemplate.execute(sellerCancelSql);
                jdbcTemplate.update(
                    "INSERT INTO public.schema_migrations (version) VALUES (?) ON CONFLICT (version) DO NOTHING;",
                    SELLER_CANCEL_VERSION
                );
                logger.info("Successfully applied seller cancellation hardening migration to database.");
            } else {
                logger.warn("Seller cancellation migration script not found in classpath: db/migration_v12_seller_cancel.sql");
            }
        } catch (Exception e) {
            if (isPostgresDatabase()) {
                // Fail closed: the previous RPC allowed unauthenticated callers to
                // cancel any order. Booting without the hardened definition would
                // leave that hole open. The script is idempotent, so restart retries.
                throw new IllegalStateException(
                        "Seller cancellation hardening failed to apply; refusing to start with the legacy RPC.",
                        e);
            }
            logger.warn("Seller cancellation migration skipped on non-PostgreSQL datasource: {}", e.getMessage());
        }
    }

    private boolean isPostgresDatabase() {
        try (java.sql.Connection connection = java.util.Objects.requireNonNull(
                jdbcTemplate.getDataSource()).getConnection()) {
            return connection.getMetaData().getDatabaseProductName()
                    .toLowerCase(java.util.Locale.ROOT).contains("postgres");
        } catch (Exception e) {
            return false;
        }
    }

    private void applyAdminDisputeMigration() {
        try {
            Integer count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM public.schema_migrations WHERE version = ?",
                Integer.class,
                ADMIN_DISPUTE_VERSION
            );

            if (count != null && count > 0) {
                logger.info("Admin dispute and order access migration [{}] is already applied. Skipping DDL on boot.", ADMIN_DISPUTE_VERSION);
                return;
            }

            logger.info("Applying admin dispute and order access migration [{}]...", ADMIN_DISPUTE_VERSION);
            ClassPathResource resource = new ClassPathResource("db/migration_v13_admin_dispute_and_order_access.sql");
            if (resource.exists()) {
                String disputeSql = StreamUtils.copyToString(resource.getInputStream(), StandardCharsets.UTF_8);
                jdbcTemplate.execute(disputeSql);
                jdbcTemplate.update(
                    "INSERT INTO public.schema_migrations (version) VALUES (?) ON CONFLICT (version) DO NOTHING;",
                    ADMIN_DISPUTE_VERSION
                );
                logger.info("Successfully applied admin dispute and order access migration to database.");
            } else {
                logger.warn("Admin dispute migration script not found in classpath: db/migration_v13_admin_dispute_and_order_access.sql");
            }
        } catch (Exception e) {
            logger.error("Failed to apply admin dispute migration: {}", e.getMessage(), e);
        }
    }

    private void applyDeleteAccountFixMigration() {
        try {
            Integer count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM public.schema_migrations WHERE version = ?",
                Integer.class,
                DELETE_ACCOUNT_FIX_VERSION
            );

            if (count != null && count > 0) {
                logger.info("Account deletion fix migration [{}] is already applied. Skipping DDL on boot.", DELETE_ACCOUNT_FIX_VERSION);
                return;
            }

            logger.info("Applying account deletion fix migration [{}]...", DELETE_ACCOUNT_FIX_VERSION);
            ClassPathResource resource = new ClassPathResource("db/migration_v14_delete_account_fix.sql");
            if (resource.exists()) {
                String deleteFixSql = StreamUtils.copyToString(resource.getInputStream(), StandardCharsets.UTF_8);
                jdbcTemplate.execute(deleteFixSql);
                jdbcTemplate.update(
                    "INSERT INTO public.schema_migrations (version) VALUES (?) ON CONFLICT (version) DO NOTHING;",
                    DELETE_ACCOUNT_FIX_VERSION
                );
                logger.info("Successfully applied account deletion fix migration to database.");
            } else {
                logger.warn("Account deletion fix migration script not found in classpath: db/migration_v14_delete_account_fix.sql");
            }
        } catch (Exception e) {
            logger.error("Failed to apply account deletion fix migration: {}", e.getMessage(), e);
        }
    }

    private void applyStoreProfilesGrantsMigration() {
        try {
            Integer count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM public.schema_migrations WHERE version = ?",
                Integer.class,
                STORE_PROFILES_GRANTS_VERSION
            );

            if (count != null && count > 0) {
                logger.info("Store profiles grants migration [{}] is already applied. Skipping DDL on boot.", STORE_PROFILES_GRANTS_VERSION);
                return;
            }

            logger.info("Applying store profiles grants migration [{}]...", STORE_PROFILES_GRANTS_VERSION);
            ClassPathResource resource = new ClassPathResource("db/migration_v15_store_profiles_grants.sql");
            if (resource.exists()) {
                String grantsSql = StreamUtils.copyToString(resource.getInputStream(), StandardCharsets.UTF_8);
                jdbcTemplate.execute(grantsSql);
                jdbcTemplate.update(
                    "INSERT INTO public.schema_migrations (version) VALUES (?) ON CONFLICT (version) DO NOTHING;",
                    STORE_PROFILES_GRANTS_VERSION
                );
                logger.info("Successfully applied store profiles grants migration to database.");
            } else {
                logger.warn("Store profiles grants migration script not found in classpath: db/migration_v15_store_profiles_grants.sql");
            }
        } catch (Exception e) {
            logger.error("Failed to apply store profiles grants migration: {}", e.getMessage(), e);
        }
    }

    private void applyCascadeProductReviewsMigration() {
        try {
            Integer count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM public.schema_migrations WHERE version = ?",
                Integer.class,
                CASCADE_PRODUCT_REVIEWS_VERSION
            );

            if (count != null && count > 0) {
                logger.info("Cascade product reviews migration [{}] is already applied. Skipping DDL on boot.", CASCADE_PRODUCT_REVIEWS_VERSION);
                return;
            }

            logger.info("Applying cascade product reviews migration [{}]...", CASCADE_PRODUCT_REVIEWS_VERSION);
            ClassPathResource resource = new ClassPathResource("db/migration_v16_cascade_product_reviews.sql");
            if (resource.exists()) {
                String cascadeSql = StreamUtils.copyToString(resource.getInputStream(), StandardCharsets.UTF_8);
                jdbcTemplate.execute(cascadeSql);
                jdbcTemplate.update(
                    "INSERT INTO public.schema_migrations (version) VALUES (?) ON CONFLICT (version) DO NOTHING;",
                    CASCADE_PRODUCT_REVIEWS_VERSION
                );
                failedMigrations.remove(CASCADE_PRODUCT_REVIEWS_VERSION);
                logger.info("Successfully applied cascade product reviews migration to database.");
            } else {
                failedMigrations.put(CASCADE_PRODUCT_REVIEWS_VERSION, "Script not found in classpath: db/migration_v16_cascade_product_reviews.sql");
                logger.warn("Cascade product reviews migration script not found in classpath: db/migration_v16_cascade_product_reviews.sql");
            }
        } catch (Exception e) {
            failedMigrations.put(CASCADE_PRODUCT_REVIEWS_VERSION, e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            logger.error("Failed to apply cascade product reviews migration: {}", e.getMessage(), e);
        }
    }

    private void applyCheckoutIdempotencyMigration() {
        try {
            Integer count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM public.schema_migrations WHERE version = ?",
                Integer.class,
                CHECKOUT_IDEMPOTENCY_VERSION
            );

            if (count != null && count > 0) {
                logger.info("Checkout idempotency migration [{}] is already applied. Skipping DDL on boot.", CHECKOUT_IDEMPOTENCY_VERSION);
                return;
            }

            logger.info("Applying checkout idempotency migration [{}]...", CHECKOUT_IDEMPOTENCY_VERSION);
            ClassPathResource resource = new ClassPathResource("db/migration_v17_checkout_idempotency.sql");
            if (resource.exists()) {
                String sql = StreamUtils.copyToString(resource.getInputStream(), StandardCharsets.UTF_8);
                jdbcTemplate.execute(sql);
                jdbcTemplate.update(
                    "INSERT INTO public.schema_migrations (version) VALUES (?) ON CONFLICT (version) DO NOTHING;",
                    CHECKOUT_IDEMPOTENCY_VERSION
                );
                failedMigrations.remove(CHECKOUT_IDEMPOTENCY_VERSION);
                logger.info("Successfully applied checkout idempotency migration to database.");
            } else {
                failedMigrations.put(CHECKOUT_IDEMPOTENCY_VERSION, "Script not found in classpath: db/migration_v17_checkout_idempotency.sql");
                logger.warn("Checkout idempotency migration script not found in classpath: db/migration_v17_checkout_idempotency.sql");
            }
        } catch (Exception e) {
            failedMigrations.put(CHECKOUT_IDEMPOTENCY_VERSION, e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            logger.error("Failed to apply checkout idempotency migration: {}", e.getMessage(), e);
        }
    }

    /**
     * Applies one versioned SQL script once, recording it in schema_migrations.
     * Failures are reported through {@link #health()} rather than aborting boot.
     */
    private void applyVersionedScript(String version, String classpathLocation) {
        try {
            Integer count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM public.schema_migrations WHERE version = ?",
                Integer.class,
                version
            );
            if (count != null && count > 0) {
                logger.info("Migration [{}] is already applied. Skipping DDL on boot.", version);
                return;
            }

            ClassPathResource resource = new ClassPathResource(classpathLocation);
            if (!resource.exists()) {
                failedMigrations.put(version, "Script not found in classpath: " + classpathLocation);
                logger.warn("Migration script not found in classpath: {}", classpathLocation);
                return;
            }

            logger.info("Applying migration [{}]...", version);
            String sql = StreamUtils.copyToString(resource.getInputStream(), StandardCharsets.UTF_8);
            jdbcTemplate.execute(sql);
            jdbcTemplate.update(
                "INSERT INTO public.schema_migrations (version) VALUES (?) ON CONFLICT (version) DO NOTHING;",
                version
            );
            failedMigrations.remove(version);
            logger.info("Successfully applied migration [{}].", version);
        } catch (Exception e) {
            failedMigrations.put(version, e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            logger.error("Failed to apply migration [{}]: {}", version, e.getMessage(), e);
        }
    }

    @Override
    public Health health() {
        if (failedMigrations.isEmpty()) {
            return Health.up().withDetail("latestVersion", DELETE_ACCOUNT_REFUNDED_VERSION).build();
        }
        return Health.status("DEGRADED")
                .withDetail("failedMigrations", failedMigrations)
                .build();
    }
}
