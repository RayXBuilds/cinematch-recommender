-- A card gets this key only on its first exposure. Its lifetime is still tied to the run.
ALTER TABLE recommendation_observations ADD COLUMN exposure_user_id BIGINT NULL;

UPDATE recommendation_observations
   SET exposure_user_id = (SELECT r.user_id FROM recommendation_runs r
                            WHERE r.id = recommendation_observations.run_id)
 WHERE exposed_at IS NOT NULL;

CREATE INDEX idx_observation_movie_user_order
    ON recommendation_observations(movie_id, exposure_user_id, exposure_order);
