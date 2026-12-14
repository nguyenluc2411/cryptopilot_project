-- T-161 (D-172): how soon after a losing trade closed an entry counts as made after the loss, for the performance
-- insights. Kept in system_setting so an administrator can tune it (SRS 3.11.8). V84 is taken by T-163.

INSERT INTO system_setting (setting_key, setting_value, value_type, description, updated_by, updated_at)
VALUES
    ('PERFORMANCE_AFTER_LOSS_MINUTES', '60', 'INT',
     'D-172. Minutes after a losing trade closed within which a new entry counts as made soon after the loss.',
     NULL, TIMESTAMPTZ '2026-01-01 00:00:00+00');
