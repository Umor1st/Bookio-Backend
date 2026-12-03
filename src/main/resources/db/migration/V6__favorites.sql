CREATE TABLE favorites (
    student_id UUID NOT NULL REFERENCES users(id),
    book_id UUID NOT NULL REFERENCES books(id),
    PRIMARY KEY (student_id, book_id)
);
