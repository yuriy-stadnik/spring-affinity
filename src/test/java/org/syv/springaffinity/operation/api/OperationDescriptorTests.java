package org.syv.springaffinity.operation.api;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.syv.springaffinity.operation.api.OperationDescriptor.*;

class OperationDescriptorTests {
    @Test
    void rejectsMissingOperation() {
        assertThrows(NullPointerException.class,
                () -> new OperationDescriptor(null, Set.of(), Map.of()));
    }

    @Test
    void capturesOldAndNewReferencesAndCommitPrerequisiteForOneSubmission() {
        ArrayList<String> oldCustomerId = new ArrayList<>(List.of("11"));
        ResourceKey order = new ResourceKey("sales", "", "public", "orders",
                ResourceKind.ROW, "orders_pk", List.of("20"));
        ResourceKey oldCustomer = new ResourceKey("sales", "", "public", "customer",
                ResourceKind.FOREIGN_KEY_REFERENCE, "customer_pk", oldCustomerId);
        ResourceKey newCustomer = new ResourceKey("sales", "", "public", "customer",
                ResourceKind.FOREIGN_KEY_REFERENCE, "customer_pk", List.of("12"));
        Set<ResourceAccess> expected = Set.of(new ResourceAccess(order, AccessMode.WRITE),
                new ResourceAccess(oldCustomer, AccessMode.REFERENCE_RELEASE),
                new ResourceAccess(newCustomer, AccessMode.REFERENCE_USE));
        HashSet<ResourceAccess> accesses = new HashSet<>(expected);
        UUID creator = UUID.randomUUID();
        HashMap<UUID, RequiredOutcome> prerequisites = new HashMap<>(Map.of(creator, RequiredOutcome.AFTER_COMMIT));

        OperationDescriptor descriptor = new OperationDescriptor(new OperationId("order.changeCustomer"),
                accesses, prerequisites);
        accesses.clear();
        prerequisites.clear();
        oldCustomerId.set(0, "12");

        assertEquals(expected, descriptor.accesses());
        assertEquals(List.of("11"), oldCustomer.normalizedComponents());
        assertEquals(Map.of(creator, RequiredOutcome.AFTER_COMMIT), descriptor.prerequisites());
        assertThrows(UnsupportedOperationException.class, () -> descriptor.accesses().clear());
        assertThrows(UnsupportedOperationException.class, () -> descriptor.prerequisites().clear());
    }

    @Test
    void rejectsUnresolvedKeyAndEmptyAccessSet() {
        assertThrows(IllegalArgumentException.class, () -> new ResourceKey("sales", "", "public", "orders",
                ResourceKind.ROW, "orders_pk", List.of()));
        assertThrows(IllegalArgumentException.class,
                () -> new OperationDescriptor(new OperationId("order.changeCustomer"), Set.of(), Map.of()));
    }
}
