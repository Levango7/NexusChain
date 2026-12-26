-- V123: support the bounded browser of recent payments for outbox gap repair,
-- and seed a clearing PROCESSING alert (disable/tune through alert-rule API if noisy).
CREATE INDEX idx_op_status_created ON orchestrated_payments (status, created_at);

INSERT IGNORE INTO alert_rules
    (name, metric_name, match_condition, threshold, window_minutes, cooldown_minutes,
     enabled, severity, description)
VALUES
    ('recovery_clearing_processing', 'nexus.recovery.clearing_processing',
     'GT', 0, 15, 60, TRUE, 'WARN',
     'Clearing orders still PROCESSING; verify ledger state/operator resolution');
