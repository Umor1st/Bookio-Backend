CREATE TABLE reservations (
    id UUID PRIMARY KEY,
    student_id UUID NOT NULL REFERENCES users(id),
    book_id UUID NOT NULL REFERENCES books(id),
    status VARCHAR(16) NOT NULL CHECK (status IN ('PROCESSING', 'APPROVED', 'ISSUED', 'OVERDUE', 'REJECTED', 'COMPLETED')),
    requested_duration_days INTEGER NOT NULL CHECK (requested_duration_days IN (14, 28)),
    approved_duration_days INTEGER CHECK (approved_duration_days IN (14, 28)),
    created_at TIMESTAMPTZ NOT NULL,
    approved_at TIMESTAMPTZ,
    pickup_deadline_at TIMESTAMPTZ,
    issued_at TIMESTAMPTZ,
    due_at TIMESTAMPTZ,
    closed_at TIMESTAMPTZ,
    close_reason VARCHAR(24) CHECK (close_reason IN ('RETURNED', 'CANCELLED_BY_STUDENT', 'CANCELLED_BY_LIBRARIAN', 'PICKUP_EXPIRED')),
    rejection_reason VARCHAR(500),
    CHECK ((approved_at IS NULL) = (approved_duration_days IS NULL)),
    CHECK ((approved_at IS NULL) = (pickup_deadline_at IS NULL)),
    CHECK ((issued_at IS NULL) = (due_at IS NULL)),
    CHECK (approved_at IS NULL OR (approved_at >= created_at AND pickup_deadline_at > approved_at)),
    CHECK (issued_at IS NULL OR (approved_at IS NOT NULL AND issued_at >= approved_at AND issued_at < pickup_deadline_at AND due_at > issued_at)),
    CHECK ((status IN ('REJECTED', 'COMPLETED')) = (closed_at IS NOT NULL)),
    CHECK ((status = 'COMPLETED') = (close_reason IS NOT NULL)),
    CHECK (closed_at IS NULL OR closed_at >= COALESCE(issued_at, approved_at, created_at)),
    CHECK (rejection_reason IS NULL OR (status = 'REJECTED' AND length(btrim(rejection_reason)) > 0)),
    CHECK (status NOT IN ('PROCESSING', 'REJECTED') OR approved_at IS NULL),
    CHECK (status <> 'APPROVED' OR (approved_at IS NOT NULL AND issued_at IS NULL)),
    CHECK (status NOT IN ('ISSUED', 'OVERDUE') OR issued_at IS NOT NULL),
    CHECK (close_reason <> 'RETURNED' OR issued_at IS NOT NULL),
    CHECK (close_reason <> 'PICKUP_EXPIRED' OR (approved_at IS NOT NULL AND issued_at IS NULL AND closed_at = pickup_deadline_at)),
    CHECK (close_reason NOT IN ('CANCELLED_BY_STUDENT', 'CANCELLED_BY_LIBRARIAN') OR
        (issued_at IS NULL AND (pickup_deadline_at IS NULL OR closed_at < pickup_deadline_at)))
);

CREATE UNIQUE INDEX reservations_one_active_per_student_book_idx
    ON reservations (student_id, book_id)
    WHERE status IN ('PROCESSING', 'APPROVED', 'ISSUED', 'OVERDUE');

CREATE INDEX reservations_book_status_idx ON reservations (book_id, status);
CREATE INDEX reservations_student_status_created_idx ON reservations (student_id, status, created_at DESC, id);
CREATE INDEX reservations_status_created_idx ON reservations (status, created_at DESC, id);
CREATE INDEX reservations_status_closed_idx ON reservations (status, closed_at DESC, id);
CREATE INDEX reservations_pickup_deadline_idx ON reservations (pickup_deadline_at) WHERE status = 'APPROVED';
CREATE INDEX reservations_due_idx ON reservations (due_at) WHERE status = 'ISSUED';
