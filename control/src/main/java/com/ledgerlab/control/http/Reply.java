package com.ledgerlab.control.http;

import org.jspecify.annotations.Nullable;

public sealed interface Reply<T> {

    int SERVER_ERROR = 500;

    record Answered<T>(int status, @Nullable T body) implements Reply<T> {
    }

    record Refused<T>(int status, String error) implements Reply<T> {
    }

    /** Timed out or cut off after connecting: the call may or may not have taken effect. */
    record NoAnswer<T>() implements Reply<T> {
    }

    /** The call never reached the service, so sending it again cannot repeat its effect. */
    record NotConnected<T>() implements Reply<T> {
    }

    record Unreadable<T>() implements Reply<T> {
    }

    default boolean isTransient() {
        return switch (this) {
            case NoAnswer<T> noAnswer -> true;
            case NotConnected<T> notConnected -> true;
            case Unreadable<T> unreadable -> true;
            case Refused<T> refused -> refused.status() >= SERVER_ERROR;
            case Answered<T> answered -> false;
        };
    }
}
