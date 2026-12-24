package org.syv.springaffinity.request.impl;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.syv.springaffinity.request.api.EntityIdentity;
import org.syv.springaffinity.operation.api.OperationId;
import org.syv.springaffinity.request.api.RequestMetadata;
import org.syv.springaffinity.request.api.SchedulingRequest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ExplicitRequestMetadataExtractorTests {
    private final ExplicitRequestMetadataExtractor extractor = new ExplicitRequestMetadataExtractor();

    @Test
    void extractsOperationAndMultipleEntityRolesWithoutRunningWork() throws Exception {
        OperationId operation = new OperationId("account.transfer");
        RequestMetadata metadata = new RequestMetadata(operation, List.of(
                new EntityIdentity("source", Account.class, 11L),
                new EntityIdentity("destination", Account.class, 22L)));
        AtomicInteger calls = new AtomicInteger();
        SchedulingRequest<String, Integer> request = new SchedulingRequest<>(
                metadata, "transfer body", calls::incrementAndGet);

        assertSame(metadata, extractor.extract(request));
        assertEquals(operation, extractor.extract(request).operation());
        assertEquals(List.of(11L, 22L), extractor.extract(request).entities().stream()
                .map(EntityIdentity::id).toList());
        assertEquals(0, calls.get());
        assertEquals(1, request.work().call());
    }

    @Test
    void runnableIsDeferredAndReturnsVoid() throws Exception {
        OperationId operation = new OperationId("account.update");
        RequestMetadata metadata = new RequestMetadata(operation,
                List.of(new EntityIdentity("account", Account.class, 11L)));
        AtomicInteger calls = new AtomicInteger();
        SchedulingRequest<String, Void> request = SchedulingRequest.fromRunnable(
                metadata, "update body", calls::incrementAndGet);

        extractor.extract(request);
        assertEquals(0, calls.get());
        assertEquals(null, request.work().call());
        assertEquals(1, calls.get());
    }

    @Test
    void requiresOperationIdAndEntityIdentitiesAndCopiesEntityList() {
        OperationId operation = new OperationId("account.update");
        ArrayList<EntityIdentity> entities = new ArrayList<>();
        entities.add(new EntityIdentity("account", Account.class, 11L));
        RequestMetadata metadata = new RequestMetadata(operation, entities);
        entities.clear();

        assertEquals(1, metadata.entities().size());
        assertThrows(UnsupportedOperationException.class, () -> metadata.entities().clear());
        assertThrows(NullPointerException.class, () -> new RequestMetadata(null, metadata.entities()));
        assertThrows(IllegalArgumentException.class, () -> new OperationId(" "));
        assertThrows(IllegalArgumentException.class, () -> new RequestMetadata(operation, List.of()));
        assertThrows(IllegalArgumentException.class, () -> new RequestMetadata(operation, List.of(
                new EntityIdentity("account", Account.class, 11L),
                new EntityIdentity("account", Account.class, 22L))));
        assertThrows(NullPointerException.class, () -> new EntityIdentity("account", Account.class, null));
        assertThrows(IllegalArgumentException.class, () -> new EntityIdentity(" ", Account.class, 11L));
    }

    @Test
    void rejectsRequestsWithoutWorkOrBody() {
        OperationId operation = new OperationId("account.update");
        RequestMetadata metadata = new RequestMetadata(operation,
                List.of(new EntityIdentity("account", Account.class, 11L)));

        assertThrows(NullPointerException.class,
                () -> new SchedulingRequest<>(metadata, null, () -> 1));
        assertThrows(NullPointerException.class,
                () -> new SchedulingRequest<>(metadata, "body", null));
        assertThrows(NullPointerException.class,
                () -> extractor.extract(null));
    }

    public static final class Account {}
}
