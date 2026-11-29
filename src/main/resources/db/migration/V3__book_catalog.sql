CREATE TABLE books (
    id UUID PRIMARY KEY,
    title VARCHAR(255) NOT NULL CHECK (title <> ''),
    publisher VARCHAR(200) NOT NULL CHECK (publisher <> ''),
    publication_year INTEGER NOT NULL CHECK (publication_year BETWEEN 1 AND 2100),
    total_copies INTEGER NOT NULL CHECK (total_copies >= 0),
    accepting_reservations BOOLEAN NOT NULL,
    series VARCHAR(200) CHECK (series <> ''),
    description TEXT CHECK (length(description) BETWEEN 1 AND 5000),
    isbn VARCHAR(13) CONSTRAINT books_isbn_key UNIQUE CHECK (isbn ~ '^(978|979)[0-9]{10}$'),
    cover_path VARCHAR,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    archived_at TIMESTAMPTZ,
    CHECK (archived_at IS NULL OR NOT accepting_reservations)
);

CREATE TABLE book_authors (
    book_id UUID NOT NULL REFERENCES books(id),
    position INTEGER NOT NULL CHECK (position >= 0),
    name VARCHAR(200) NOT NULL CHECK (name <> ''),
    PRIMARY KEY (book_id, position)
);

CREATE TABLE genres (
    id UUID PRIMARY KEY,
    name VARCHAR(80) NOT NULL CHECK (name <> ''),
    normalized_name TEXT NOT NULL UNIQUE CHECK (normalized_name <> '')
);

CREATE TABLE book_genres (
    book_id UUID NOT NULL REFERENCES books(id),
    genre_id UUID NOT NULL REFERENCES genres(id),
    PRIMARY KEY (book_id, genre_id)
);

CREATE INDEX book_genres_genre_id_idx ON book_genres (genre_id);
