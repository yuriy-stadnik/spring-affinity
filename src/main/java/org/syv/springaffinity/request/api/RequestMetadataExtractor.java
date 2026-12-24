package org.syv.springaffinity.request.api;

/** Extracts metadata before a request is resolved into an operation descriptor. */
public interface RequestMetadataExtractor<R> {
    RequestMetadata extract(R request);
}
