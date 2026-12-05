package com.ledgerlab.generator.gateway;

import java.util.Locale;

public enum ResponseKind {
    ACCEPTED(true, false),
    INVALID(true, false),
    /** 503 busy: an answer, the transfer was not taken. */
    BUSY(true, false),
    /** 503 stopping: the instance was shutting down; not taken, but the client was not served. */
    STOPPING(true, true),
    SERVER_ERROR(true, true),
    /** No connection: the request never left. */
    NOT_CONNECTED(true, true),
    /** Timeout or broken connection after the request may have left. */
    NO_RESPONSE(true, true),
    /** The client itself failed to send; says nothing about the bank. */
    SEND_ERROR(false, false),
    CANCELLED(false, false);

    private final boolean aboutTheBank;
    private final boolean error;

    ResponseKind(boolean aboutTheBank, boolean error) {
        this.aboutTheBank = aboutTheBank;
        this.error = error;
    }

    public boolean isAboutTheBank() {
        return aboutTheBank;
    }

    /** The client got no answer it could use: a 5xx other than busy, or no answer at all. */
    public boolean isError() {
        return error;
    }

    public String tag() {
        return name().toLowerCase(Locale.ROOT).replace('_', '-');
    }
}
