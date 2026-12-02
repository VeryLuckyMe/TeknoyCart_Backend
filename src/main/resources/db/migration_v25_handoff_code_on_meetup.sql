-- ============================================================================
-- V25: Issue a fresh handover code whenever an order enters MEETUP_SCHEDULED
--      without one
--
-- The web admin's "Authorize Meetup Reschedule" dispute ruling moves an order
-- from DISPUTED / NEEDS_REVIEW straight to MEETUP_SCHEDULED with a plain
-- UPDATE of status. The admin role may only update status, refund_reference
-- and dispute_ruling, so the order arrived with no handover code (or with the
-- stale one from before the dispute). The buyer saw "------", the rotating QR
-- answered 410, and the seller could not verify until someone rescheduled.
--
-- This trigger fills in a new 6-digit code, its timestamp and a zero attempt
-- count for any transition INTO MEETUP_SCHEDULED that did not set a new code
-- itself. Paths that already issue a code (schedule_meetup_as_seller and the
-- Spring /orders/{id}/schedule endpoint) change handoff_otp in the same
-- UPDATE, so the trigger leaves them alone. Rescheduling an order that is
-- already MEETUP_SCHEDULED is also untouched.
--
-- The code uses the same CSPRNG expression as V19 (gen_random_uuid()).
-- Idempotent: safe to run more than once.
-- ============================================================================

CREATE OR REPLACE FUNCTION public.orders_issue_handoff_code_on_meetup()
RETURNS TRIGGER
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public, pg_temp
AS $$
BEGIN
    IF NEW.status::TEXT = 'MEETUP_SCHEDULED'
       AND OLD.status::TEXT IS DISTINCT FROM 'MEETUP_SCHEDULED'
       AND NEW.handoff_otp IS NOT DISTINCT FROM OLD.handoff_otp THEN
        NEW.handoff_otp := (100000 + (('x' || substr(replace(gen_random_uuid()::text, '-', ''), 1, 8))::bit(32)::bigint % 900000))::text;
        NEW.otp_created_at := now();
        NEW.otp_failed_attempts := 0;
        NEW.seller_handed_off := false;
    END IF;
    RETURN NEW;
END;
$$;

REVOKE ALL ON FUNCTION public.orders_issue_handoff_code_on_meetup() FROM PUBLIC, anon, authenticated;

DROP TRIGGER IF EXISTS trg_orders_issue_handoff_code_on_meetup ON public.orders;
CREATE TRIGGER trg_orders_issue_handoff_code_on_meetup
    BEFORE UPDATE OF status ON public.orders
    FOR EACH ROW
    EXECUTE FUNCTION public.orders_issue_handoff_code_on_meetup();
