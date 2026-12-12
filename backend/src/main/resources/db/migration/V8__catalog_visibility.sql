ALTER TABLE movies ADD COLUMN listed BOOLEAN NOT NULL DEFAULT TRUE;

-- Keep a source identity after an explicit permanent deletion. A regular hide keeps the movie.
CREATE TABLE catalog_exclusions (
    source_url VARCHAR(500) PRIMARY KEY,
    deleted_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
