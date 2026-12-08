package com.payguard.analytics.core;

/** Topics the analytics services read (docs/05-event-catalog.md). */
public final class Topics {

    public static final String PAYMENT_EVENTS = "payments.payment.events.v1";
    public static final String FRAUD_DECISIONS = "fraud.decision.events.v1";
    public static final String LEDGER_POSTINGS = "ledger.posting.events.v1";
    public static final String WEBHOOK_DELIVERIES = "notifications.webhook-delivery.events.v1";

    private Topics() {}

    public static String deadLetter(String topic) {
        return topic + ".dlt";
    }
}
