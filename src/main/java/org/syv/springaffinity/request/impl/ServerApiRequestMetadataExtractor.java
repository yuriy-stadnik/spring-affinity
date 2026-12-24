package org.syv.springaffinity.request.impl;

import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import org.syv.springaffinity.request.api.EntityIdentity;
import org.syv.springaffinity.operation.api.OperationId;
import org.syv.springaffinity.request.api.RequestMetadata;
import org.syv.springaffinity.request.api.RequestMetadataExtractor;

/** Derives entity identities from a known server API's typed request body. */
public final class ServerApiRequestMetadataExtractor<B> implements RequestMetadataExtractor<B> {
    private final OperationId operation;
    private final Function<? super B, ? extends List<EntityIdentity>> entityIdentities;

    public ServerApiRequestMetadataExtractor(
            OperationId operation,
            Function<? super B, ? extends List<EntityIdentity>> entityIdentities) {
        this.operation = Objects.requireNonNull(operation, "operation");
        this.entityIdentities = Objects.requireNonNull(entityIdentities, "entityIdentities");
    }

    @Override
    public RequestMetadata extract(B body) {
        Objects.requireNonNull(body, "body");
        return new RequestMetadata(operation, entityIdentities.apply(body));
    }
}
