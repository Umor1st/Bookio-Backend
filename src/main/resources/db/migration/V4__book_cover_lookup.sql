CREATE UNIQUE INDEX books_cover_path_key ON books (cover_path) WHERE cover_path IS NOT NULL;
