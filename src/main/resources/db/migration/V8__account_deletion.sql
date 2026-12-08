ALTER TABLE users
    ADD COLUMN deleted_at TIMESTAMPTZ,
    ALTER COLUMN login DROP NOT NULL,
    ALTER COLUMN password_hash DROP NOT NULL,
    ALTER COLUMN last_name DROP NOT NULL,
    ALTER COLUMN first_name DROP NOT NULL,
    DROP CONSTRAINT users_check;

ALTER TABLE users
    ADD CONSTRAINT users_account_data_check CHECK (
        (deleted_at IS NULL
            AND login IS NOT NULL AND password_hash IS NOT NULL
            AND last_name IS NOT NULL AND first_name IS NOT NULL
            AND (
                (role = 'STUDENT' AND grade IS NOT NULL AND grade BETWEEN 1 AND 11
                    AND class_letter IS NOT NULL AND length(btrim(class_letter)) BETWEEN 1 AND 5
                    AND class_letter = btrim(class_letter))
                OR (role = 'LIBRARIAN' AND grade IS NULL AND class_letter IS NULL)
            ))
        OR (deleted_at IS NOT NULL AND role = 'STUDENT'
            AND login IS NULL AND password_hash IS NULL
            AND last_name IS NULL AND first_name IS NULL AND middle_name IS NULL
            AND grade IS NULL AND class_letter IS NULL)
    );
