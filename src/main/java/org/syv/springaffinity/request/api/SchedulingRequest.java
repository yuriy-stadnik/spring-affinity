package org.syv.springaffinity.request.api;

import java.util.Objects;
import java.util.concurrent.Callable;

/** Request input retained until metadata resolution and scheduler admission. */
public record SchedulingRequest<B, T>(RequestMetadata metadata, B body, Callable<T> work) {
    public SchedulingRequest {
        Objects.requireNonNull(metadata, "metadata");
        Objects.requireNonNull(body, "body");
        Objects.requireNonNull(work, "work");
    }

    public static <B> SchedulingRequest<B, Void> fromRunnable(
            RequestMetadata metadata, B body, Runnable work) {
        Objects.requireNonNull(work, "work");
        return new SchedulingRequest<>(metadata, body, () -> {
            work.run();
            return null;
        });
    }

    /** Constructs the same request envelope when a server API derives metadata from its body. */
    public static <B, T> SchedulingRequest<B, T> fromServerApi(
            B body, Callable<T> work, RequestMetadataExtractor<? super B> extractor) {
        Objects.requireNonNull(body, "body");
        Objects.requireNonNull(work, "work");
        Objects.requireNonNull(extractor, "extractor");
        return new SchedulingRequest<>(extractor.extract(body), body, work);
    }
}
