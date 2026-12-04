CREATE TABLE reviews (
    id UUID PRIMARY KEY,
    student_id UUID NOT NULL REFERENCES users(id),
    book_id UUID NOT NULL REFERENCES books(id),
    rating INTEGER NOT NULL CHECK (rating BETWEEN 1 AND 5),
    text TEXT NOT NULL CHECK (char_length(text) BETWEEN 1 AND 1000),
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    UNIQUE (student_id, book_id)
);

CREATE INDEX reviews_book_created_idx ON reviews (book_id, created_at DESC, id);

CREATE INDEX reservations_issued_student_book_idx ON reservations (student_id, book_id)
    WHERE issued_at IS NOT NULL;
