-- 8 events: merchant A (3 payments), merchant B (1 payment). Inserted twice by the test
-- with the SAME insert_deduplication_token to prove retried batches are not double counted.
-- Rows: A/p1 approved+captured 49.99; A/p2 fraud-declined; A/p3 approved+captured 100.00 then refunded 20.00;
-- B/p4 approved+captured 5.00 while fraud-service was down (unscored fallback).
-- (ClickHouse parses VALUES as data: no comments between rows.)
INSERT INTO payguard.payment_events
    (event_id, event_type, occurred_at, merchant_id, payment_id, aggregate_version, status, capture_method, currency,
     amount_minor, amount_captured_minor, amount_refunded_minor, event_amount_minor,
     card_brand, card_country, card_funding, card_bin, card_fingerprint, customer_email_hash,
     ip_country, device_type, billing_country, fraud_decision, fraud_score, fraud_reasons,
     fraud_degraded, fraud_unscored, decline_source, decline_code, created_at)
VALUES
('01938000-0000-7000-8000-000000000101', 'PaymentAuthorized', '2026-12-05 10:00:01.000', '0193a1b2-0000-7000-8000-0000000000aa', '01938000-0000-7000-8000-00000000a001', 1, 'AUTHORIZED', 'automatic', 'INR', 4999, 0, 0, 0, 'visa', 'IN', 'credit', '424242', 'fp1', 'eh1', 'IN', 'mobile', 'IN', 'APPROVE', 12, [], false, false, '', '', '2026-12-05 10:00:01.000'),
('01938000-0000-7000-8000-000000000102', 'PaymentCaptured',   '2026-12-05 10:00:01.000', '0193a1b2-0000-7000-8000-0000000000aa', '01938000-0000-7000-8000-00000000a001', 2, 'CAPTURED',   'automatic', 'INR', 4999, 4999, 0, 4999, 'visa', 'IN', 'credit', '424242', 'fp1', 'eh1', 'IN', 'mobile', 'IN', 'APPROVE', 12, [], false, false, '', '', '2026-12-05 10:00:01.000'),
('01938000-0000-7000-8000-000000000201', 'PaymentDeclined',   '2026-12-05 10:00:20.000', '0193a1b2-0000-7000-8000-0000000000aa', '01938000-0000-7000-8000-00000000a002', 1, 'DECLINED',   'automatic', 'INR', 250000, 0, 0, 0, 'mastercard', 'US', 'prepaid', '555555', 'fp2', 'eh2', 'NG', 'desktop', 'US', 'DECLINE', 93, ['velocity_cards_per_ip_10m', 'country_mismatch'], false, false, 'FRAUD', 'fraud_declined', '2026-12-05 10:00:20.000'),
('01938000-0000-7000-8000-000000000301', 'PaymentAuthorized', '2026-12-05 10:00:40.000', '0193a1b2-0000-7000-8000-0000000000aa', '01938000-0000-7000-8000-00000000a003', 1, 'AUTHORIZED', 'automatic', 'INR', 10000, 0, 0, 0, 'rupay', 'IN', 'debit', '608001', 'fp3', 'eh3', 'IN', 'mobile', 'IN', 'APPROVE', 20, [], false, false, '', '', '2026-12-05 10:00:40.000'),
('01938000-0000-7000-8000-000000000302', 'PaymentCaptured',   '2026-12-05 10:00:40.000', '0193a1b2-0000-7000-8000-0000000000aa', '01938000-0000-7000-8000-00000000a003', 2, 'CAPTURED',   'automatic', 'INR', 10000, 10000, 0, 10000, 'rupay', 'IN', 'debit', '608001', 'fp3', 'eh3', 'IN', 'mobile', 'IN', 'APPROVE', 20, [], false, false, '', '', '2026-12-05 10:00:40.000'),
('01938000-0000-7000-8000-000000000303', 'RefundSucceeded',   '2026-12-05 10:00:55.000', '0193a1b2-0000-7000-8000-0000000000aa', '01938000-0000-7000-8000-00000000a003', 3, 'PARTIALLY_REFUNDED', 'automatic', 'INR', 10000, 10000, 2000, 2000, 'rupay', 'IN', 'debit', '608001', 'fp3', 'eh3', 'IN', 'mobile', 'IN', 'APPROVE', 20, [], false, false, '', '', '2026-12-05 10:00:40.000'),
('01938000-0000-7000-8000-000000000401', 'PaymentAuthorized', '2026-12-05 10:00:30.000', '0193a1b2-0000-7000-8000-0000000000bb', '01938000-0000-7000-8000-00000000a004', 1, 'AUTHORIZED', 'automatic', 'INR', 500, 0, 0, 0, 'visa', 'IN', 'credit', '411111', 'fp4', 'eh4', 'IN', 'tablet', 'IN', 'APPROVE', 0, [], true, true, '', '', '2026-12-05 10:00:30.000'),
('01938000-0000-7000-8000-000000000402', 'PaymentCaptured',   '2026-12-05 10:00:30.000', '0193a1b2-0000-7000-8000-0000000000bb', '01938000-0000-7000-8000-00000000a004', 2, 'CAPTURED',   'automatic', 'INR', 500, 500, 0, 500, 'visa', 'IN', 'credit', '411111', 'fp4', 'eh4', 'IN', 'tablet', 'IN', 'APPROVE', 0, [], true, true, '', '', '2026-12-05 10:00:30.000');
