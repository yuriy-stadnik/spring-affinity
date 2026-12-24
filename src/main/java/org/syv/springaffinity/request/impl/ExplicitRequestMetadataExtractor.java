package org.syv.springaffinity.request.impl;

import java.util.Objects;
import org.syv.springaffinity.request.api.RequestMetadata;
import org.syv.springaffinity.request.api.RequestMetadataExtractor;
import org.syv.springaffinity.request.api.SchedulingRequest;

/** Extracts metadata already included in a scheduling request. */
public final class ExplicitRequestMetadataExtractor
        implements RequestMetadataExtractor<SchedulingRequest<?, ?>> {
    @Override
    public RequestMetadata extract(SchedulingRequest<?, ?> request) {
        return Objects.requireNonNull(request, "request").metadata();
    }
}
