package com.payguard.analytics.core;

/** An event that can't be mapped (missing or malformed fields). The ingestor sends it to the DLT. */
public class InvalidEventException extends RuntimeException {

    public InvalidEventException(String message) {
        super(message);
    }
}
