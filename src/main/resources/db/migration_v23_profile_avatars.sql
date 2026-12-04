-- ============================================================================
-- TeknoyCart v23: profile pictures (SRS FR-04)
-- Apply manually in the Supabase SQL editor. Safe to re-run.
-- ============================================================================
--
-- No new table. A user has at most one picture, so it is one column on
-- public.users. The image itself lives in the `avatars` storage bucket under
-- `<user_id>/<file>`.
--
-- Security notes
--   * public_profiles used to read avatar_url from auth.users metadata, which
--     exposed auth.users (see patch_public_profiles_hardening_2026_10_31.sql).
--     It now reads public.users.avatar_url, so there is still no auth.users
--     join and the view stays security_invoker + authenticated-only.
--   * A CHECK constraint only accepts URLs that point into the caller's own
--     folder of the avatars bucket, so a user cannot set an arbitrary
--     external URL (tracking pixel, someone else's picture).
--   * Storage policies only let a user write inside their own folder.
-- ============================================================================

BEGIN;

-- 1. Column ------------------------------------------------------------------
ALTER TABLE public.users
    ADD COLUMN IF NOT EXISTS avatar_url text;

ALTER TABLE public.users
    DROP CONSTRAINT IF EXISTS users_avatar_url_own_bucket;

ALTER TABLE public.users
    ADD CONSTRAINT users_avatar_url_own_bucket CHECK (
        avatar_url IS NULL
        OR avatar_url ~ (
            '^https://[a-z0-9-]+\.supabase\.co/storage/v1/object/public/avatars/'
            || user_id::text
            || '/[A-Za-z0-9_.-]+$'
        )
    );

-- Column grants: readable by signed-in users (it is shown on public profile
-- cards), and editable on the user's own row (users RLS limits UPDATE to
-- auth.uid() = user_id).
GRANT SELECT (avatar_url) ON public.users TO authenticated;
GRANT UPDATE (avatar_url) ON public.users TO authenticated;

-- 2. public_profiles view: real avatar instead of NULL ----------------------
CREATE OR REPLACE VIEW public.public_profiles
    WITH (security_invoker = true)
AS
SELECT u.user_id,
       u.full_name,
       u.avatar_url,
       u.is_seller_verified,
       u.last_seen_at
FROM public.users u;

REVOKE ALL PRIVILEGES ON public.public_profiles FROM anon, PUBLIC;
GRANT SELECT ON public.public_profiles TO authenticated;

COMMENT ON VIEW public.public_profiles IS
    'RLS-respecting public profile card for signed-in users only. No auth.users join and no PII. avatar_url comes from public.users (v23).';

-- 3. Storage bucket ------------------------------------------------------------
-- Public read so Image.network works without signed URLs. 2 MB cap, images only.
INSERT INTO storage.buckets (id, name, public, file_size_limit, allowed_mime_types)
VALUES ('avatars', 'avatars', true, 2097152,
        ARRAY['image/jpeg', 'image/png', 'image/webp'])
ON CONFLICT (id) DO UPDATE
    SET public             = EXCLUDED.public,
        file_size_limit    = EXCLUDED.file_size_limit,
        allowed_mime_types = EXCLUDED.allowed_mime_types;

-- 4. Storage policies: own folder only ---------------------------------------
DROP POLICY IF EXISTS "avatars_select_own" ON storage.objects;
CREATE POLICY "avatars_select_own"
    ON storage.objects FOR SELECT TO authenticated
    USING (bucket_id = 'avatars'
           AND (storage.foldername(name))[1] = auth.uid()::text);

DROP POLICY IF EXISTS "avatars_insert_own" ON storage.objects;
CREATE POLICY "avatars_insert_own"
    ON storage.objects FOR INSERT TO authenticated
    WITH CHECK (bucket_id = 'avatars'
                AND (storage.foldername(name))[1] = auth.uid()::text);

DROP POLICY IF EXISTS "avatars_update_own" ON storage.objects;
CREATE POLICY "avatars_update_own"
    ON storage.objects FOR UPDATE TO authenticated
    USING (bucket_id = 'avatars'
           AND (storage.foldername(name))[1] = auth.uid()::text)
    WITH CHECK (bucket_id = 'avatars'
                AND (storage.foldername(name))[1] = auth.uid()::text);

DROP POLICY IF EXISTS "avatars_delete_own" ON storage.objects;
CREATE POLICY "avatars_delete_own"
    ON storage.objects FOR DELETE TO authenticated
    USING (bucket_id = 'avatars'
           AND (storage.foldername(name))[1] = auth.uid()::text);

COMMIT;

NOTIFY pgrst, 'reload schema';

-- ============================================================================
-- Verify (read-only):
--   SELECT column_name FROM information_schema.columns
--    WHERE table_schema = 'public' AND table_name = 'users' AND column_name = 'avatar_url';
--   SELECT id, public, file_size_limit FROM storage.buckets WHERE id = 'avatars';
--   SELECT policyname FROM pg_policies
--    WHERE schemaname = 'storage' AND tablename = 'objects' AND policyname LIKE 'avatars_%';
-- Rollback:
--   ALTER TABLE public.users DROP CONSTRAINT IF EXISTS users_avatar_url_own_bucket;
--   (re-run patch_public_profiles_hardening_2026_10_31.sql, then)
--   ALTER TABLE public.users DROP COLUMN IF EXISTS avatar_url;
-- ============================================================================
