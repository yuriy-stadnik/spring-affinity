package org.syv.springaffinity.request.api;

import org.syv.springaffinity.operation.api.OperationId;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** The operation and entity identities supplied with or derived for a request. */
public record RequestMetadata(OperationId operation, List<EntityIdentity> entities) {
    public RequestMetadata {
        Objects.requireNonNull(operation, "operation");
        entities = List.copyOf(entities);
        if (entities.isEmpty()) {
            throw new IllegalArgumentException("at least one entity identity is required");
        }
        Set<String> roles = new HashSet<>();
        for (EntityIdentity entity : entities) {
            if (!roles.add(entity.role())) {
                throw new IllegalArgumentException("duplicate entity role: " + entity.role());
            }
        }
    }
}
