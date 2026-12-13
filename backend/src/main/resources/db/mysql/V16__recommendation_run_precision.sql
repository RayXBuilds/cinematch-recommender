-- H2's default TIMESTAMP already stores microseconds. Keep old timestamps unchanged.
ALTER TABLE recommendation_runs
    MODIFY COLUMN created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6);
