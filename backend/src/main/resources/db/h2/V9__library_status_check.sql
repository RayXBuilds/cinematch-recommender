-- H2 2.4.240 can retain the migration session in an IN-list CHECK after pool rotation.
-- Install the replacement first so the table remains constrained throughout the migration.
ALTER TABLE library_entries ADD CONSTRAINT IF NOT EXISTS valid_library_state
    CHECK (CASE status WHEN 'WATCHLIST' THEN 1 WHEN 'WATCHED' THEN 1 ELSE 0 END = 1);
ALTER TABLE library_entries DROP CONSTRAINT IF EXISTS valid_library_status;
