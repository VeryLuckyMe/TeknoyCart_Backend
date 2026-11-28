-- ============================================================================
-- V23: A GCash order cannot reach the meetup / handover until it is paid
--
-- Both ways of scheduling a meetup (the Spring /orders/{id}/schedule endpoint
-- and the schedule_meetup_as_seller() database function) accepted an ACCEPTED
-- order regardless of payment method. The app hides the button for unpaid
-- GCash orders, but a direct request could still move an unpaid GCash order to
-- MEETUP_SCHEDULED, after which the handover (and the payout) would go ahead
-- with no money in escrow.
--
-- This trigger enforces the rule on the orders table itself, so it covers
-- every current path and any future one. A GCash order may only enter
-- MEETUP_SCHEDULED from a paid or already-scheduled state.
-- Cash on Pickup orders are not affected.
-- ============================================================================

CREATE OR REPLACE FUNCTION public.orders_require_gcash_paid_before_meetup()
RETURNS TRIGGER
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public, pg_temp
AS $$
BEGIN
    IF NEW.status::TEXT = 'MEETUP_SCHEDULED'
       AND OLD.status::TEXT IS DISTINCT FROM 'MEETUP_SCHEDULED'
       AND COALESCE(NEW.payment_method::TEXT, '') = 'GCASH'
       AND OLD.status::TEXT NOT IN ('ESCROWED', 'PAYMENT_VERIFIED', 'NEEDS_REVIEW', 'READY_FOR_PICKUP') THEN
        RAISE EXCEPTION 'GCASH_PAYMENT_REQUIRED'
            USING HINT = 'GCash orders must be paid before the meetup is scheduled.';
    END IF;
    RETURN NEW;
END;
$$;

REVOKE ALL ON FUNCTION public.orders_require_gcash_paid_before_meetup() FROM PUBLIC, anon, authenticated;

DROP TRIGGER IF EXISTS trg_orders_require_gcash_paid_before_meetup ON public.orders;
CREATE TRIGGER trg_orders_require_gcash_paid_before_meetup
    BEFORE UPDATE OF status ON public.orders
    FOR EACH ROW
    EXECUTE FUNCTION public.orders_require_gcash_paid_before_meetup();
