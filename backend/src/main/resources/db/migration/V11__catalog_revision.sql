-- Increment once per committed catalog edit or import, not once per movie.
CREATE TABLE catalog_revision (
    id INT PRIMARY KEY,
    revision BIGINT NOT NULL
);
INSERT INTO catalog_revision(id, revision) VALUES (1, 0);
