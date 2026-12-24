package org.syv.springaffinity.request.impl;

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

class ServerApiRequestMetadataExtractorTests {
    @Test
    void serverDerivesMetadataFromTypedBodyBeforeSchedulingWithoutRunningWork() throws Exception {
        OperationId operation = new OperationId("account.transfer");
        ServerApiRequestMetadataExtractor<TransferBody> extractor =
                new ServerApiRequestMetadataExtractor<>(operation, body -> List.of(
                        new EntityIdentity("source", Account.class, body.sourceId()),
                        new EntityIdentity("destination", Account.class, body.destinationId())));
        TransferBody body = new TransferBody(11L, 22L);
        AtomicInteger calls = new AtomicInteger();

        SchedulingRequest<TransferBody, Integer> request = SchedulingRequest.fromServerApi(
                body, calls::incrementAndGet, extractor);
        RequestMetadata metadata = request.metadata();

        assertSame(body, request.body());
        assertEquals(operation, metadata.operation());
        assertEquals(List.of(11L, 22L), metadata.entities().stream()
                .map(EntityIdentity::id).toList());
        assertEquals(0, calls.get());
        assertEquals(1, request.work().call());
    }

    @Test
    void serverExtractorRejectsMissingOrInvalidIdentities() {
        OperationId operation = new OperationId("account.transfer");
        ServerApiRequestMetadataExtractor<TransferBody> extractor =
                new ServerApiRequestMetadataExtractor<>(operation, body -> List.of());

        assertThrows(IllegalArgumentException.class,
                () -> SchedulingRequest.fromServerApi(new TransferBody(11L, 22L), () -> 1, extractor));
        assertThrows(NullPointerException.class, () -> extractor.extract(null));
    }

    private record TransferBody(long sourceId, long destinationId) {}

    private static final class Account {}
}
