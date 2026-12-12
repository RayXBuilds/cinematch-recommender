-- Keep each browse order intact through its ascending id tie-breaker.
-- Trailing listed covers the visibility count without leading on a low-selectivity flag.
ALTER TABLE movies
    ADD INDEX idx_movies_listed_popular (rating_count DESC, rating DESC, id ASC, listed),
    ADD INDEX idx_movies_listed_rating (rating DESC, rating_count DESC, id ASC, listed),
    ADD INDEX idx_movies_listed_recent (release_year DESC, rating DESC, id ASC, listed);
