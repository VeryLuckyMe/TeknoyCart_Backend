-- ============================================================================
-- V26: Let accounts with refunded orders be deleted
--
-- V14's delete_user_account() refuses deletion while the user has any order
-- that is not finished. Its list of finished statuses left out the refund end
-- states, so a seller whose only remaining order showed "Refunded" in the app
-- (REFUND_COMPLETED, or the legacy REFUNDED) was told to "complete or cancel"
-- orders they had no way to act on.
--
-- Finished statuses: COMPLETED, CANCELLED, REJECTED, RETURN_COMPLETED,
-- REFUND_COMPLETED, REFUNDED. Everything else (including REFUND_PENDING,
-- DISPUTED and NEEDS_REVIEW, where money is still unresolved) still blocks.
-- The comparison is on status::TEXT so a status missing from the column's
-- type cannot make the guard fail.
--
-- Idempotent: safe to run more than once.
-- ============================================================================

CREATE OR REPLACE FUNCTION public.delete_user_account()
RETURNS void
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public, pg_temp
AS $$
DECLARE
    v_uid UUID := auth.uid();
    v_active_orders_count INTEGER := 0;
BEGIN
    IF v_uid IS NULL THEN
        RAISE EXCEPTION 'User not authenticated';
    END IF;

    -- Guard against orders that are still in progress (as buyer or seller).
    SELECT COUNT(*)
      INTO v_active_orders_count
      FROM public.orders
     WHERE (buyer_id = v_uid OR seller_id = v_uid)
       AND status::TEXT NOT IN (
           'COMPLETED', 'CANCELLED', 'REJECTED', 'RETURN_COMPLETED',
           'REFUND_COMPLETED', 'REFUNDED'
       );

    IF v_active_orders_count > 0 THEN
        RAISE EXCEPTION 'CANNOT_DELETE_ACTIVE_ORDERS: Cannot delete account while you have active transactions or pending handoffs.';
    END IF;

    IF to_regclass('public.seller_verifications') IS NOT NULL THEN
        UPDATE public.seller_verifications
           SET reviewed_by = NULL
         WHERE reviewed_by = v_uid;
    END IF;

    IF to_regclass('public.order_returns') IS NOT NULL THEN
        UPDATE public.order_returns
           SET requested_by = NULL
         WHERE requested_by = v_uid;
    END IF;

    DELETE FROM public.users WHERE user_id = v_uid;
    DELETE FROM auth.users WHERE id = v_uid;
END;
$$;

REVOKE ALL ON FUNCTION public.delete_user_account() FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.delete_user_account() TO authenticated, service_role;

NOTIFY pgrst, 'reload schema';
