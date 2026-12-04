-- ============================================================================
-- TeknoyCart v24: store branding (SRS FR-04: store banner and description)
-- Apply manually in the Supabase SQL editor, after v23. Safe to re-run.
-- ============================================================================
--
-- No new table. store_profiles already has `description` and `banner_url`;
-- this adds `logo_url`. Images live in the `store-images` storage bucket under
-- `<seller_id>/logo_<ms>.<ext>` and `<seller_id>/banner_<ms>.<ext>`.
--
-- Security notes
--   * CHECK constraints only accept logo/banner URLs that point into the
--     seller's own folder of the store-images bucket, so a seller cannot set an
--     arbitrary external URL (tracking pixel, someone else's image).
--   * Storage policies only let a seller write inside their own folder.
--   * store_profiles RLS (comprehensive_rls_policies.sql) already limits
--     INSERT/UPDATE to auth.uid() = seller_id.
-- ============================================================================

BEGIN;

-- 1. Column ------------------------------------------------------------------
ALTER TABLE public.store_profiles
    ADD COLUMN IF NOT EXISTS logo_url text;

-- banner_url was never written by the app. Clear any value that would fail
-- the new constraint so the constraint can be added.
UPDATE public.store_profiles
   SET banner_url = NULL
 WHERE banner_url IS NOT NULL
   AND banner_url !~ (
        '^https://[a-z0-9-]+\.supabase\.co/storage/v1/object/public/store-images/'
        || seller_id::text || '/[A-Za-z0-9_.-]+$');

ALTER TABLE public.store_profiles
    DROP CONSTRAINT IF EXISTS store_profiles_logo_url_own_bucket;
ALTER TABLE public.store_profiles
    ADD CONSTRAINT store_profiles_logo_url_own_bucket CHECK (
        logo_url IS NULL
        OR logo_url ~ (
            '^https://[a-z0-9-]+\.supabase\.co/storage/v1/object/public/store-images/'
            || seller_id::text
            || '/[A-Za-z0-9_.-]+$'
        )
    );

ALTER TABLE public.store_profiles
    DROP CONSTRAINT IF EXISTS store_profiles_banner_url_own_bucket;
ALTER TABLE public.store_profiles
    ADD CONSTRAINT store_profiles_banner_url_own_bucket CHECK (
        banner_url IS NULL
        OR banner_url ~ (
            '^https://[a-z0-9-]+\.supabase\.co/storage/v1/object/public/store-images/'
            || seller_id::text
            || '/[A-Za-z0-9_.-]+$'
        )
    );

-- The app limits descriptions to 300 characters; the database caps them at
-- 1000. NOT VALID so an old, longer row does not block this migration.
ALTER TABLE public.store_profiles
    DROP CONSTRAINT IF EXISTS store_profiles_description_length;
ALTER TABLE public.store_profiles
    ADD CONSTRAINT store_profiles_description_length CHECK (
        description IS NULL OR char_length(description) <= 1000
    ) NOT VALID;

-- Column grants, matching the other storefront columns: readable by anyone
-- who can see the storefront, writable on the seller's own row.
GRANT SELECT (logo_url) ON public.store_profiles TO anon, authenticated;
GRANT INSERT (logo_url) ON public.store_profiles TO authenticated;
GRANT UPDATE (logo_url) ON public.store_profiles TO authenticated;

-- 2. Storage bucket ------------------------------------------------------------
-- Public read so Image.network works without signed URLs. 2 MB cap, images only.
INSERT INTO storage.buckets (id, name, public, file_size_limit, allowed_mime_types)
VALUES ('store-images', 'store-images', true, 2097152,
        ARRAY['image/jpeg', 'image/png', 'image/webp'])
ON CONFLICT (id) DO UPDATE
    SET public             = EXCLUDED.public,
        file_size_limit    = EXCLUDED.file_size_limit,
        allowed_mime_types = EXCLUDED.allowed_mime_types;

-- 3. Storage policies: own folder only ---------------------------------------
DROP POLICY IF EXISTS "store_images_select_own" ON storage.objects;
CREATE POLICY "store_images_select_own"
    ON storage.objects FOR SELECT TO authenticated
    USING (bucket_id = 'store-images'
           AND (storage.foldername(name))[1] = auth.uid()::text);

DROP POLICY IF EXISTS "store_images_insert_own" ON storage.objects;
CREATE POLICY "store_images_insert_own"
    ON storage.objects FOR INSERT TO authenticated
    WITH CHECK (bucket_id = 'store-images'
                AND (storage.foldername(name))[1] = auth.uid()::text);

DROP POLICY IF EXISTS "store_images_update_own" ON storage.objects;
CREATE POLICY "store_images_update_own"
    ON storage.objects FOR UPDATE TO authenticated
    USING (bucket_id = 'store-images'
           AND (storage.foldername(name))[1] = auth.uid()::text)
    WITH CHECK (bucket_id = 'store-images'
                AND (storage.foldername(name))[1] = auth.uid()::text);

DROP POLICY IF EXISTS "store_images_delete_own" ON storage.objects;
CREATE POLICY "store_images_delete_own"
    ON storage.objects FOR DELETE TO authenticated
    USING (bucket_id = 'store-images'
           AND (storage.foldername(name))[1] = auth.uid()::text);

COMMIT;

NOTIFY pgrst, 'reload schema';

-- ============================================================================
-- Verify (read-only):
--   SELECT column_name FROM information_schema.columns
--    WHERE table_schema = 'public' AND table_name = 'store_profiles'
--      AND column_name IN ('logo_url', 'banner_url', 'description');
--   SELECT id, public, file_size_limit FROM storage.buckets WHERE id = 'store-images';
-- Rollback:
--   ALTER TABLE public.store_profiles DROP CONSTRAINT IF EXISTS store_profiles_logo_url_own_bucket;
--   ALTER TABLE public.store_profiles DROP CONSTRAINT IF EXISTS store_profiles_banner_url_own_bucket;
--   ALTER TABLE public.store_profiles DROP CONSTRAINT IF EXISTS store_profiles_description_length;
--   ALTER TABLE public.store_profiles DROP COLUMN IF EXISTS logo_url;
-- ============================================================================
