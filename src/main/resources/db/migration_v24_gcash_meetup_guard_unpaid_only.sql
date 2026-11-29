-- ============================================================================
-- V24: Narrow the V23 GCash meetup guard to unpaid states only
--
-- V23 allowed a GCash order into MEETUP_SCHEDULED only from a short list of
-- paid states. That also blocked a legitimate path: the web admin's
-- "Authorize return / reset meetup schedule" dispute ruling moves a DISPUTED
-- order (already paid) back to MEETUP_SCHEDULED.
--
-- The guard now names the states in which a GCash order has NOT been paid and
-- blocks only those. Every other transition behaves exactly as before V23.
-- Cash on Pickup orders are still not affected.
-- ============================================================================

CREATE OR REPLACE FUNCTION public.orders_require_gcash_paid_before_meetup()
RETURNS TRIGGER
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public, pg_temp
AS $$
BEGIN
    IF NEW.status::TEXT = 'MEETUP_SCHEDULED'
       AND COALESCE(NEW.payment_method::TEXT, '') = 'GCASH'
       AND OLD.status::TEXT IN ('PLACED', 'ACCEPTED', 'AWAITING_PAYMENT', 'PAYMENT_SUBMITTED',
                                'CANCELLED', 'INQUIRY_SENT', 'PENDING_SELLER_ACCEPT',
                                'APPROVED', 'SELLER_ACCEPTED') THEN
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
