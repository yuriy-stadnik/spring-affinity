package org.syv.springaffinity.dependency.api;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Provider-neutral static facts collected from ORM, schema, Spring, or configuration.
 * Attributes contain metadata only, never request IDs, pool observations, or transaction outcomes.
 * Lists preserve order (in particular composite key columns and referenced columns).
 */
public record DependencyMetadata(List<Node> nodes, List<Edge> edges) {
    public DependencyMetadata {
        nodes = List.copyOf(nodes);
        edges = List.copyOf(edges);
    }

    public enum NodeKind {
        ENTITY, TABLE, PRIMARY_KEY, UNIQUE_KEY, FOREIGN_KEY, CONSTRAINT,
        OPERATION, TRANSACTION_MANAGER, DATA_SOURCE, EXECUTOR, CONNECTION_POOL, SCHEDULER
    }

    /** These are metadata relationships, not predecessor/commit edges in an execution DAG. */
    public enum EdgeKind {
        MAPS_TO, SECONDARY_TABLE, INHERITS_FROM, KEY_OF, REFERENCES,
        ASSOCIATION, JOIN_TABLE, CASCADE, ORPHAN_REMOVAL, DERIVED_IDENTITY,
        CONSTRAINS, DECLARED_ACCESS, USES_TRANSACTION_MANAGER, ROUTES_TO,
        USES_EXECUTOR, USES_POOL, LIMITED_BY
    }

    /**
     * Identity belongs to a metadata namespace, normally a registered DataSource key.
     * Collectors must use the same IDs for shared facts and preserve database identifier case.
     */
    public record NodeId(NodeKind kind, String namespace, String name) {
        public NodeId {
            Objects.requireNonNull(kind, "kind");
            requireText(namespace, "namespace");
            requireText(name, "name");
        }

        /** Length-delimited components avoid ambiguity with quoted names containing dots. */
        public static NodeId table(String dataSource, String catalog, String schema, String table) {
            requireText(table, "table");
            return new NodeId(NodeKind.TABLE, dataSource,
                    component(catalog) + component(schema) + component(table));
        }

        /** Stable identity for a named key/constraint, qualified by its physical table. */
        public static NodeId key(NodeKind kind, NodeId table, String name) {
            if (table.kind() != NodeKind.TABLE || (kind != NodeKind.PRIMARY_KEY
                    && kind != NodeKind.UNIQUE_KEY && kind != NodeKind.FOREIGN_KEY
                    && kind != NodeKind.CONSTRAINT)) {
                throw new IllegalArgumentException("A key/constraint must belong to a TABLE");
            }
            requireText(name, "key name");
            return new NodeId(kind, table.namespace(), component(table.name()) + component(name));
        }

        private static String component(String value) {
            Objects.requireNonNull(value, "physical identifier; use empty string for absent catalog/schema");
            return value.length() + ":" + value;
        }
    }

    /** Ordered string values permit provider extensions without coupling the core to Hibernate. */
    public record Node(NodeId id, Map<String, List<String>> attributes) {
        public Node {
            Objects.requireNonNull(id, "id");
            attributes = copyAttributes(attributes);
        }
    }

    /** Qualifier distinguishes, for example, billingAccount and shippingAccount associations. */
    public record EdgeId(NodeId from, NodeId to, EdgeKind kind, String qualifier) {
        public EdgeId {
            Objects.requireNonNull(from, "from");
            Objects.requireNonNull(to, "to");
            Objects.requireNonNull(kind, "kind");
            requireText(qualifier, "qualifier");
        }
    }

    public record Edge(NodeId from, NodeId to, EdgeKind kind, String qualifier,
                       Map<String, List<String>> attributes) {
        public Edge {
            new EdgeId(from, to, kind, qualifier);
            attributes = copyAttributes(attributes);
        }

        public EdgeId id() {
            return new EdgeId(from, to, kind, qualifier);
        }
    }

    static Map<String, List<String>> copyAttributes(Map<String, List<String>> attributes) {
        var copy = new LinkedHashMap<String, List<String>>();
        attributes.forEach((key, values) -> {
            requireText(key, "attribute name");
            copy.put(key, List.copyOf(values));
        });
        return Collections.unmodifiableMap(copy);
    }

    static void requireText(String value, String label) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(label + " must not be blank");
        }
    }
}
