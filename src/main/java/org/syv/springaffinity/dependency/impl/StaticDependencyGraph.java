package org.syv.springaffinity.dependency.impl;

import org.syv.springaffinity.dependency.api.DependencyMetadataCollector;

import java.util.*;

import static org.syv.springaffinity.dependency.api.DependencyMetadata.*;

/**
 * Immutable directed multigraph of potential dependencies and configured restrictions.
 * Cycles are valid. No edge implies runtime conflict without resolved access scope and keys.
 * Publish a new snapshot after re-collecting; readers never observe a partially built graph.
 */
public final class StaticDependencyGraph {
    private final Map<NodeId, Node> nodes;
    private final Map<EdgeId, Edge> edges;
    private final Map<NodeId, Set<String>> nodeSources;
    private final Map<EdgeId, Set<String>> edgeSources;
    private final Map<NodeId, List<Edge>> outgoing;
    private final Map<NodeId, List<Edge>> incoming;

    private StaticDependencyGraph(Map<NodeId, Node> nodes, Map<EdgeId, Edge> edges,
                                  Map<NodeId, Set<String>> nodeSources,
                                  Map<EdgeId, Set<String>> edgeSources) {
        this.nodes = Collections.unmodifiableMap(new LinkedHashMap<>(nodes));
        this.edges = Collections.unmodifiableMap(new LinkedHashMap<>(edges));
        this.nodeSources = freezeSources(nodeSources);
        this.edgeSources = freezeSources(edgeSources);
        this.outgoing = index(edges.values().stream().toList(), true);
        this.incoming = index(edges.values().stream().toList(), false);
    }

    /**
     * Merge identical or complementary facts; reject conflicting attribute values explicitly.
     * Endpoints may come from a later collector. No source silently overrides another source.
     */
    public static StaticDependencyGraph collect(List<? extends DependencyMetadataCollector> collectors) {
        var nodes = new LinkedHashMap<NodeId, Node>();
        var edges = new LinkedHashMap<EdgeId, Edge>();
        var nodeSources = new LinkedHashMap<NodeId, Set<String>>();
        var edgeSources = new LinkedHashMap<EdgeId, Set<String>>();
        var seenSources = new LinkedHashSet<String>();
        for (var collector : List.copyOf(collectors)) {
            String source = collector.sourceId();
            if (source == null || source.isBlank()) {
                throw new IllegalArgumentException("sourceId must not be blank");
            }
            if (!seenSources.add(source)) {
                throw new IllegalArgumentException("Duplicate collector sourceId: " + source);
            }
            var metadata = Objects.requireNonNull(collector.collect(), "Metadata from " + source);
            for (var node : metadata.nodes()) {
                var previous = nodes.get(node.id());
                nodes.put(node.id(), previous == null ? node : new Node(node.id(), merge(
                        previous.attributes(), node.attributes(), node.id(), source)));
                nodeSources.computeIfAbsent(node.id(), ignored -> new LinkedHashSet<>()).add(source);
            }
            for (var edge : metadata.edges()) {
                var previous = edges.get(edge.id());
                edges.put(edge.id(), previous == null ? edge : new Edge(edge.from(), edge.to(),
                        edge.kind(), edge.qualifier(), merge(previous.attributes(), edge.attributes(),
                        edge.id(), source)));
                edgeSources.computeIfAbsent(edge.id(), ignored -> new LinkedHashSet<>()).add(source);
            }
        }
        for (var edge : edges.values()) {
            if (!nodes.containsKey(edge.from()) || !nodes.containsKey(edge.to())) {
                throw new IllegalArgumentException("Unresolved endpoint for " + edge.id()
                        + " from " + edgeSources.get(edge.id()));
            }
        }
        return new StaticDependencyGraph(nodes, edges, nodeSources, edgeSources);
    }

    public Map<NodeId, Node> nodes() { return nodes; }
    public Map<EdgeId, Edge> edges() { return edges; }
    public Optional<Node> node(NodeId id) { return Optional.ofNullable(nodes.get(id)); }
    public List<Edge> outgoing(NodeId id) { return outgoing.getOrDefault(id, List.of()); }
    public List<Edge> incoming(NodeId id) { return incoming.getOrDefault(id, List.of()); }
    public Set<String> nodeSources(NodeId id) { return nodeSources.getOrDefault(id, Set.of()); }
    public Set<String> edgeSources(EdgeId id) { return edgeSources.getOrDefault(id, Set.of()); }

    private static Map<String, List<String>> merge(Map<String, List<String>> existing,
                                                   Map<String, List<String>> additional,
                                                   Object id, String source) {
        var result = new LinkedHashMap<>(existing);
        additional.forEach((key, values) -> {
            var previous = result.putIfAbsent(key, values);
            if (previous != null && !previous.equals(values)) {
                throw new IllegalArgumentException("Conflicting attribute '" + key + "' for " + id
                        + " from " + source);
            }
        });
        return result;
    }

    private static <K> Map<K, Set<String>> freezeSources(Map<K, Set<String>> sources) {
        var copy = new LinkedHashMap<K, Set<String>> ();
        sources.forEach((id, values) -> copy.put(id,
                Collections.unmodifiableSet(new LinkedHashSet<>(values))));
        return Collections.unmodifiableMap(copy);
    }

    private static Map<NodeId, List<Edge>> index(List<Edge> edges, boolean outgoing) {
        var result = new LinkedHashMap<NodeId, List<Edge>>();
        for (var edge : edges) {
            result.computeIfAbsent(outgoing ? edge.from() : edge.to(), ignored -> new ArrayList<>()).add(edge);
        }
        result.replaceAll((id, values) -> List.copyOf(values));
        return Collections.unmodifiableMap(result);
    }
}
