package org.syv.springaffinity.runtime.graph.impl;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.syv.springaffinity.operation.api.OperationDescriptor;
import org.syv.springaffinity.operation.api.OperationId;
import org.syv.springaffinity.runtime.graph.api.OperationNode;

import static org.junit.jupiter.api.Assertions.*;
import static org.syv.springaffinity.operation.api.OperationDescriptor.*;

class DefaultOperationNodeTests {
    @Test
    void keepsBothDirectionsForSeveralDependentsAndDeduplicatesLinks() {
        DefaultOperationNode parent = node();
        DefaultOperationNode first = node();
        DefaultOperationNode second = node();

        assertTrue(first.addDependency(parent));
        assertTrue(second.addDependency(parent));
        assertFalse(first.addDependency(parent));
        assertEquals(Set.of(first, second), parent.outgoing());
        assertEquals(Set.of(parent), first.incoming());
        assertNotEquals(first.submissionId(), second.submissionId());

        assertTrue(first.removeDependency(parent));
        assertFalse(first.removeDependency(parent));
        assertTrue(first.incoming().isEmpty());
        assertEquals(Set.of(second), parent.outgoing());
        assertEquals(Set.of(parent), second.incoming());
    }

    @Test
    void rejectsCyclesWithoutChangingExistingReferences() {
        DefaultOperationNode first = node();
        DefaultOperationNode middle = node();
        DefaultOperationNode last = node();
        middle.addDependency(first);
        last.addDependency(middle);

        assertThrows(IllegalArgumentException.class, () -> first.addDependency(last));
        assertThrows(IllegalArgumentException.class, () -> first.addDependency(first));
        assertTrue(first.incoming().isEmpty());
        assertTrue(last.outgoing().isEmpty());
        assertEquals(Set.of(middle), first.outgoing());
        assertEquals(Set.of(middle), last.incoming());
    }

    @Test
    void snapshotsCannotMutateGraphAndDoNotChangeAfterNewLinks() {
        DefaultOperationNode parent = node();
        DefaultOperationNode child = node();
        Set<OperationNode> snapshot = parent.outgoing();
        child.addDependency(parent);

        assertTrue(snapshot.isEmpty());
        assertThrows(UnsupportedOperationException.class, () -> parent.outgoing().clear());
        assertEquals(Set.of(child), parent.outgoing());
    }

    private static DefaultOperationNode node() {
        ResourceKey account = new ResourceKey("bank", "", "public", "account",
                ResourceKind.ROW, "account_pk", List.of("11"));
        OperationDescriptor descriptor = new OperationDescriptor(new OperationId("account.update"),
                Set.of(new ResourceAccess(account, AccessMode.WRITE)), Map.of());
        return new DefaultOperationNode(descriptor);
    }
}
