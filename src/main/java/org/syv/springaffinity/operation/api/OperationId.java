package org.syv.springaffinity.operation.api;

/** Stable identifier for an operation registered by the server. */
public record OperationId(String value) {
    public OperationId {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("operation ID must not be blank");
        }
    }
}
