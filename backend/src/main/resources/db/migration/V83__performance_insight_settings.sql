-- T-160 (D-169): the two thresholds of the performance insights, kept in system_setting so an administrator
-- can tune them (SRS 3.11.8). Earlier migrations are not edited.
--
--   * PERFORMANCE_MIN_TRADES: below this many closed trades the page says the sample is too small to judge an edge.
--   * PERFORMANCE_LESSON_MIN_TRADES: a lesson is drawn from a group of trades only when the group holds at least
--     this many, so one unlucky trade is not reported as a habit.

INSERT INTO system_setting (setting_key, setting_value, value_type, description, updated_by, updated_at)
VALUES
    ('PERFORMANCE_MIN_TRADES', '20', 'INT',
     'D-169. Closed trades below which the performance insights call the sample too small to judge an edge.',
     NULL, TIMESTAMPTZ '2026-01-01 00:00:00+00'),
    ('PERFORMANCE_LESSON_MIN_TRADES', '5', 'INT',
     'D-169. The fewest trades a group needs before the performance insights draw a lesson from it.',
     NULL, TIMESTAMPTZ '2026-01-01 00:00:00+00');
