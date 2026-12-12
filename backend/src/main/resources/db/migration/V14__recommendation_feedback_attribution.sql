ALTER TABLE recommendation_observations ADD COLUMN dismissed_at TIMESTAMP NULL;
-- First-exposure order within a user's history of each film. Existing data has no such order.
ALTER TABLE recommendation_observations ADD COLUMN exposure_order BIGINT NOT NULL DEFAULT 0;
