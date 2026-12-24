package org.syv.springaffinity.request.api;

import java.util.Objects;

/** An explicitly identified entity involved in one request. */
public record EntityIdentity(String role, Class<?> entityType, Object id) {
    public EntityIdentity {
        if (role == null || role.isBlank()) {
            throw new IllegalArgumentException("entity role must not be blank");
        }
        Objects.requireNonNull(entityType, "entityType");
        Objects.requireNonNull(id, "id");
    }
}
