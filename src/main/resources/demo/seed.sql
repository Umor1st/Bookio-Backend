INSERT INTO users (id, login, password_hash, last_name, first_name, middle_name,
                   grade, class_letter, role, status, created_at, updated_at)
SELECT ('7cb10000-7c85-4b33-8c51-00000000000' || n)::uuid, login,
       current_setting('bookio.demo_password_hash'), last_name, first_name, middle_name,
       grade, letter, 'STUDENT', status, now() - interval '90 days', now() - interval '90 days'
FROM (VALUES
    (1, 'demo.vera', 'Чернильникова', 'Вера', 'Ильинична', 8, 'А', 'ACTIVE'),
    (2, 'demo.maksim', 'Книжников', 'Максим', 'Олегович', 9, 'Б', 'ACTIVE'),
    (3, 'demo.anya', 'Сказкина', 'Анна', NULL, 7, 'А', 'ACTIVE'),
    (4, 'demo.lev', 'Переплётов', 'Лев', NULL, 8, 'Б', 'PENDING'),
    (5, 'demo.ira', 'Страничкина', 'Ирина', NULL, 10, 'А', 'REJECTED')
) AS fixture(n, login, last_name, first_name, middle_name, grade, letter, status);

INSERT INTO books (id, title, publisher, publication_year, total_copies, accepting_reservations,
                   series, description, created_at, updated_at, archived_at)
SELECT ('7cb10000-7c85-4b33-8c51-00000000010' || n)::uuid, title, 'Школьная полка', pub_year, copies,
       accepting, series, description, now() - interval '90 days', now() - interval '90 days',
       CASE WHEN archived THEN now() - interval '1 day' END
FROM (VALUES
    (1, 'Карта дождливого города', 2021, 4, true, 'На школьной полке', 'Друзья находят карту улиц, которые меняются после дождя.', false),
    (2, 'Голоса старой обсерватории', 2020, 1, true, NULL, 'Кружок астрономии получает странное сообщение.', false),
    (3, 'Стеклянный маяк', 2019, 2, true, NULL, 'На острове вновь зажигается заброшенный маяк.', false),
    (4, 'Ласточки над рекой', 2022, 0, true, NULL, 'Записки о птицах и жизни на реке.', false),
    (5, 'Письма из зимнего сада', 2023, 3, false, 'На школьной полке', 'Семейная история начинается с найденного письма.', false),
    (6, 'Тетрадь лесника', 2016, 1, false, NULL, 'Зарисовки из полевого дневника.', true)
) AS fixture(n, title, pub_year, copies, accepting, series, description, archived);

INSERT INTO book_authors (book_id, position, name)
SELECT ('7cb10000-7c85-4b33-8c51-00000000010' || n)::uuid, position, name
FROM (VALUES (1, 0, 'Лидия Ветрова'), (1, 1, 'Антон Листьев'), (2, 0, 'Мария Зарянская'),
             (3, 0, 'Алексей Берестов'), (4, 0, 'Виктор Полянский'), (5, 0, 'Нина Тихолесье'),
             (6, 0, 'Виктор Полянский')) AS fixture(n, position, name);

INSERT INTO genres (id, name, normalized_name)
VALUES (gen_random_uuid(), 'Приключения', 'приключения'), (gen_random_uuid(), 'Фантастика', 'фантастика'),
       (gen_random_uuid(), 'Природа', 'природа'), (gen_random_uuid(), 'Проза', 'проза')
ON CONFLICT (normalized_name) DO NOTHING;

INSERT INTO book_genres (book_id, genre_id)
SELECT ('7cb10000-7c85-4b33-8c51-00000000010' || n)::uuid, genres.id
FROM (VALUES (1, 'приключения'), (1, 'фантастика'), (2, 'фантастика'), (3, 'приключения'),
             (4, 'природа'), (5, 'проза'), (6, 'природа')) AS fixture(n, genre)
JOIN genres ON genres.normalized_name = fixture.genre;

INSERT INTO reservations (id, student_id, book_id, status, requested_duration_days, approved_duration_days,
                          created_at, approved_at, pickup_deadline_at, issued_at, due_at, closed_at,
                          close_reason, rejection_reason)
SELECT ('7cb10000-7c85-4b33-8c51-00000000020' || n)::uuid,
       ('7cb10000-7c85-4b33-8c51-00000000000' || student)::uuid,
       ('7cb10000-7c85-4b33-8c51-00000000010' || book)::uuid,
       status, days, CASE WHEN approved_hours IS NOT NULL THEN days END,
       now() - created_hours * interval '1 hour',
       now() - approved_hours * interval '1 hour',
       now() - approved_hours * interval '1 hour' + interval '72 hours',
       now() - issued_hours * interval '1 hour',
       now() - issued_hours * interval '1 hour' + days * interval '24 hours',
       now() - closed_hours * interval '1 hour', close_reason, rejection_reason
FROM (VALUES
    (1, 1, 1, 'PROCESSING', 14,   2, NULL, NULL, NULL, NULL, NULL),
    (2, 2, 2, 'APPROVED',   28,   5,    1, NULL, NULL, NULL, NULL),
    (3, 1, 3, 'ISSUED',     14,  31,   28,   24, NULL, NULL, NULL),
    (4, 3, 3, 'OVERDUE',    14, 580,  575,  570, NULL, NULL, NULL),
    (5, 2, 1, 'COMPLETED',  14, 490,  478,  470,  190, 'RETURNED', NULL),
    (6, 1, 2, 'REJECTED',   14, 145, NULL, NULL,  141, NULL, 'Экземпляр был недоступен.'),
    (7, 2, 6, 'COMPLETED',  28, 450,  446,  440,  180, 'RETURNED', NULL),
    (8, 1, 5, 'COMPLETED',  14, 100,   90, NULL,   18, 'PICKUP_EXPIRED', NULL),
    (9, 3, 1, 'COMPLETED',  14, 200, NULL, NULL,  197, 'CANCELLED_BY_STUDENT', NULL)
) AS fixture(n, student, book, status, days, created_hours, approved_hours, issued_hours, closed_hours,
             close_reason, rejection_reason);

INSERT INTO favorites (student_id, book_id) VALUES
    ('7cb10000-7c85-4b33-8c51-000000000001', '7cb10000-7c85-4b33-8c51-000000000101'),
    ('7cb10000-7c85-4b33-8c51-000000000001', '7cb10000-7c85-4b33-8c51-000000000102'),
    ('7cb10000-7c85-4b33-8c51-000000000002', '7cb10000-7c85-4b33-8c51-000000000103');

INSERT INTO reviews (id, student_id, book_id, rating, text, created_at, updated_at) VALUES
    ('7cb10000-7c85-4b33-8c51-000000000301', '7cb10000-7c85-4b33-8c51-000000000002',
     '7cb10000-7c85-4b33-8c51-000000000101', 5, 'Понравилось, как меняется карта после каждого дождя.',
     now() - interval '7 days', now() - interval '7 days'),
    ('7cb10000-7c85-4b33-8c51-000000000302', '7cb10000-7c85-4b33-8c51-000000000003',
     '7cb10000-7c85-4b33-8c51-000000000103', 4, 'Загадку маяка читаешь почти до последней страницы.',
     now() - interval '6 days', now() - interval '6 days');
