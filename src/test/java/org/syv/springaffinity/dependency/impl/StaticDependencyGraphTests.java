package org.syv.springaffinity.dependency.impl;

import org.junit.jupiter.api.Test;
import org.syv.springaffinity.dependency.api.DependencyMetadata;
import org.syv.springaffinity.dependency.api.DependencyMetadataCollector;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.syv.springaffinity.dependency.api.DependencyMetadata.*;

class StaticDependencyGraphTests {
    private final NodeId account = new NodeId(NodeKind.ENTITY, "primary", "Account");
    private final NodeId table = NodeId.table("primary", "bank", "public", "account");

    @Test
    void combinesCollectorsAndPreservesProvenanceAndPhysicalTableSharing() {
        var alias = new NodeId(NodeKind.ENTITY, "primary", "AccountSummary");
        var mapping = new Edge(account, table, EdgeKind.MAPS_TO, "primary", Map.of());
        var graph = StaticDependencyGraph.collect(List.of(
                source("orm", List.of(new Node(account, Map.of()),
                        new Node(alias, Map.of()), new Node(table, Map.of("columns", List.of("id")))),
                        List.of(mapping, new Edge(alias, table, EdgeKind.MAPS_TO, "primary", Map.of()))),
                source("jdbc", List.of(new Node(table, Map.of("primaryKey", List.of("id")))), List.of())));

        assertEquals(3, graph.nodes().size());
        assertEquals(Set.of("orm", "jdbc"), graph.nodeSources(table));
        assertEquals(List.of("id"), graph.node(table).orElseThrow().attributes().get("primaryKey"));
        assertEquals(2, graph.incoming(table).size());
        assertEquals(Set.of("orm"), graph.edgeSources(mapping.id()));
        assertEquals(List.of(mapping), graph.outgoing(account));
    }

    @Test
    void retainsCompositeKeyOrderAndRelationshipQualifiers() {
        var key = NodeId.key(NodeKind.PRIMARY_KEY, table, "account_pk");
        var graph = StaticDependencyGraph.collect(List.of(source("schema", List.of(
                new Node(table, Map.of()), new Node(key, Map.of("columns", List.of("tenant_id", "id")))),
                List.of(new Edge(key, table, EdgeKind.KEY_OF, "pk", Map.of())))));
        assertEquals(List.of("tenant_id", "id"), graph.node(key).orElseThrow().attributes().get("columns"));
        assertNotEquals(table, NodeId.table("replica", "bank", "public", "account"));
        assertNotEquals(table, NodeId.table("primary", "bank", "archive", "account"));
        assertNotEquals(NodeId.table("a", "", "b.c", "d"), NodeId.table("a", "", "b", "c.d"));
        assertNotEquals(key, NodeId.key(NodeKind.PRIMARY_KEY,
                NodeId.table("primary", "bank", "archive", "account"), "account_pk"));
    }

    @Test
    void staticRelationshipsMayBeCyclicWithoutBecomingExecutionDependencies() {
        var child = new NodeId(NodeKind.ENTITY, "primary", "Child");
        var graph = StaticDependencyGraph.collect(List.of(source("orm", List.of(
                new Node(account, Map.of()), new Node(child, Map.of())), List.of(
                new Edge(account, child, EdgeKind.ASSOCIATION, "children", Map.of("mappedBy", List.of("parent"))),
                new Edge(child, account, EdgeKind.ASSOCIATION, "parent", Map.of("cascade", List.of("PERSIST")))))));
        assertEquals(2, graph.edges().size());
    }

    @Test
    void rejectsDanglingReferencesAndContradictoryMetadata() {
        assertThrows(IllegalArgumentException.class, () -> StaticDependencyGraph.collect(List.of(
                source("orm", List.of(new Node(account, Map.of())), List.of(
                        new Edge(account, table, EdgeKind.MAPS_TO, "primary", Map.of()))))));
        var error = assertThrows(IllegalArgumentException.class, () -> StaticDependencyGraph.collect(List.of(
                source("orm", List.of(new Node(table, Map.of("columns", List.of("id")))), List.of()),
                source("jdbc", List.of(new Node(table, Map.of("columns", List.of("other")))), List.of()))));
        assertTrue(error.getMessage().contains("columns"));
        assertTrue(error.getMessage().contains("jdbc"));
    }

    @Test
    void snapshotsAreDeeplyImmutable() {
        var values = new ArrayList<>(List.of("id"));
        var nodes = new ArrayList<>(List.of(new Node(table, Map.of("columns", values))));
        var metadata = new DependencyMetadata(nodes, List.of());
        values.add("changed");
        nodes.clear();
        var graph = StaticDependencyGraph.collect(List.of(new DependencyMetadataCollector() {
            public String sourceId() { return "test"; }
            public DependencyMetadata collect() { return metadata; }
        }));
        assertEquals(List.of("id"), graph.node(table).orElseThrow().attributes().get("columns"));
        assertThrows(UnsupportedOperationException.class, () -> graph.nodes().clear());
        assertThrows(UnsupportedOperationException.class, () -> graph.nodeSources(table).clear());
        assertThrows(UnsupportedOperationException.class, () -> graph.node(table).orElseThrow()
                .attributes().get("columns").add("bad"));
    }

    @Test
    void preservesTransactionAndCapacityTemplatesWithoutAddingOrdering() {
        var operation = new NodeId(NodeKind.OPERATION, "app", "AccountService.transfer(long,long)");
        var pool = new NodeId(NodeKind.CONNECTION_POOL, "app", "primary");
        var usesPool = new Edge(operation, pool, EdgeKind.USES_POOL, "primary",
                Map.of("peakConnectionDemand", List.of("2")));
        var graph = StaticDependencyGraph.collect(List.of(source("spring", List.of(
                new Node(operation, Map.of("propagation", List.of("REQUIRES_NEW"),
                        "isolation", List.of("READ_COMMITTED")))), List.of(usesPool)),
                source("configuration", List.of(new Node(pool, Map.of(
                        "maximumPoolSize", List.of("10"), "reservedConnections", List.of("2")))), List.of())));
        assertEquals(List.of("REQUIRES_NEW"), graph.node(operation).orElseThrow().attributes().get("propagation"));
        assertEquals(List.of("2"), graph.outgoing(operation).getFirst().attributes().get("peakConnectionDemand"));
        assertEquals(List.of("10"), graph.node(pool).orElseThrow().attributes().get("maximumPoolSize"));
        assertEquals(1, graph.edges().size());
    }

    @Test
    void deduplicatesEdgesMergesTheirAttributesAndKeepsDifferentQualifiers() {
        var original = new Edge(account, table, EdgeKind.MAPS_TO, "primary", Map.of());
        var enriched = new Edge(account, table, EdgeKind.MAPS_TO, "primary", Map.of("readOnly", List.of("true")));
        var other = new Edge(account, table, EdgeKind.MAPS_TO, "secondary", Map.of());
        var graph = StaticDependencyGraph.collect(List.of(
                source("orm", List.of(new Node(account, Map.of()), new Node(table, Map.of())), List.of(original)),
                source("declaration", List.of(), List.of(enriched, other))));
        assertEquals(2, graph.edges().size());
        assertEquals(Set.of("orm", "declaration"), graph.edgeSources(original.id()));
        assertEquals(enriched, graph.edges().get(original.id()));
        assertThrows(UnsupportedOperationException.class, () -> graph.outgoing(account).clear());
    }

    @Test
    void rejectsConflictingEdgeAttributesAndDuplicateSources() {
        var first = source("first", List.of(new Node(account, Map.of()), new Node(table, Map.of())), List.of(
                new Edge(account, table, EdgeKind.DECLARED_ACCESS, "access", Map.of("accessMode", List.of("READ")))));
        var second = source("second", List.of(), List.of(
                new Edge(account, table, EdgeKind.DECLARED_ACCESS, "access", Map.of("accessMode", List.of("WRITE")))));
        assertThrows(IllegalArgumentException.class, () -> StaticDependencyGraph.collect(List.of(first, second)));
        assertThrows(IllegalArgumentException.class, () -> StaticDependencyGraph.collect(List.of(first, first)));
        assertThrows(IllegalArgumentException.class, () -> new NodeId(NodeKind.ENTITY, "", "Account"));
        assertThrows(IllegalArgumentException.class, () -> NodeId.key(NodeKind.ENTITY, table, "bad"));
    }

    @Test
    void propagatesCollectionFailureAndSupportsEmptySnapshots() {
        var failure = new IllegalStateException("Schema unavailable");
        var collector = new DependencyMetadataCollector() {
            public String sourceId() { return "broken"; }
            public DependencyMetadata collect() { throw failure; }
        };
        assertSame(failure, assertThrows(IllegalStateException.class,
                () -> StaticDependencyGraph.collect(List.of(collector))));
        var empty = StaticDependencyGraph.collect(List.of());
        assertTrue(empty.nodes().isEmpty());
        assertTrue(empty.node(table).isEmpty());
        assertTrue(empty.outgoing(table).isEmpty());
        assertTrue(empty.incoming(table).isEmpty());
    }

    private DependencyMetadataCollector source(String id, List<Node> nodes, List<Edge> edges) {
        return new DependencyMetadataCollector() {
            public String sourceId() { return id; }
            public DependencyMetadata collect() { return new DependencyMetadata(nodes, edges); }
        };
    }
}
