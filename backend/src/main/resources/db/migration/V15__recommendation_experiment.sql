-- Existing and non-experimental requests have no assignment or long-tail classification.
ALTER TABLE recommendation_runs ADD COLUMN experiment_id VARCHAR(32) NULL;
ALTER TABLE recommendation_runs ADD COLUMN experiment_arm VARCHAR(9) NULL;
ALTER TABLE recommendation_runs ADD CONSTRAINT valid_recommendation_experiment CHECK (
    (experiment_id IS NULL AND experiment_arm IS NULL)
    OR (experiment_id IS NOT NULL
        AND CASE experiment_arm WHEN 'control' THEN 1 WHEN 'treatment' THEN 1 ELSE 0 END = 1)
);
ALTER TABLE recommendation_observations ADD COLUMN long_tail BOOLEAN NULL;
