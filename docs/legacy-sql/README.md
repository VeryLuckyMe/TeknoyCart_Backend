# Legacy SQL scripts

Historical record only. Nothing here is built, deployed or run by the backend.

- Most of these scripts were run by hand in the Supabase SQL editor during
  earlier hardening phases (OTP security, RLS, PayMongo, KYC, audit integrity).
  Their changes are already in the database.
- A few are older copies of files that now live in `src/main/resources/db/`.
  The copies in `src/main/resources/db/` are the current ones.
- The `.py` files are old manual test scripts. They are not part of `mvn test`.

Live migrations are in `src/main/resources/db/`. `DatabaseMigrationRunner`
applies them on boot.
