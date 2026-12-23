-- V122: default AlertEngine rules for recovery gauges (operators may tune/disable
-- through the alert-rule API). Pending refunds awaiting approval/confirmation and
-- FAILED completion outbox rows require operator attention.
INSERT IGNORE INTO alert_rules
    (name, metric_name, match_condition, threshold, window_minutes, cooldown_minutes,
     enabled, severity, description)
VALUES
    ('recovery_refund_pending_approval', 'nexus.recovery.refund_pending_approval',
     'GT', 0, 15, 60, TRUE, 'WARN',
     'Refunds awaiting signing approval; verify approval link/operator action'),
    ('recovery_refund_pending_confirmation', 'nexus.recovery.refund_pending_confirmation',
     'GT', 0, 15, 30, TRUE, 'WARN',
     'Refunds awaiting PSP finality; verify connector query/reconciler'),
    ('recovery_completion_outbox_failed', 'nexus.recovery.completion_outbox_failed',
     'GT', 0, 5, 15, TRUE, 'CRITICAL',
     'FAILED payment completion outbox rows; inspect and replay after fixing downstream');
