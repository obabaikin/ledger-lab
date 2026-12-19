package com.ledgerlab.gateway.service;

import java.time.Duration;
import java.util.UUID;

/** The submission may still be written after this: to the client it is unknown, as any other 5xx. */
public class AcceptTimeoutException extends RuntimeException {

    public AcceptTimeoutException(UUID transferId, Duration timeout) {
        super("No answer from the writers for transfer " + transferId + " within " + timeout);
    }
}
