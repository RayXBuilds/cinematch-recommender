CREATE INDEX idx_library_recent ON library_entries(user_id, updated_at, movie_id, status);
CREATE INDEX idx_reviews_recent ON reviews(user_id, updated_at, movie_id, stars);
