-- A new run always has its own UUID. Legacy unfinished runs have no owner.
ALTER TABLE recommendation_models ADD COLUMN lease_until TIMESTAMP(3) NULL;
