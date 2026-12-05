package com.ledgerlab.gateway.service;

public enum RefusalReason {
    INFLIGHT("inflight"),
    ADMISSION("admission");

    public static final String TAG = "reason";

    private final String tagValue;

    RefusalReason(String tagValue) {
        this.tagValue = tagValue;
    }

    public String tagValue() {
        return tagValue;
    }
}
