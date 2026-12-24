package org.syv.springaffinity.runtime.graph.impl;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.syv.springaffinity.runtime.graph.api.OperationNode;
import org.syv.springaffinity.operation.api.OperationDescriptor;

/**
 * Mutable graph structure owned by a future scheduler coordinator. All reads and mutations
 * must run on that coordinator's thread or under its shared lock. This class does not execute
 * work or interpret dependency outcomes.
 */
public final class DefaultOperationNode implements OperationNode {
    private final UUID submissionId = UUID.randomUUID();
    private final OperationDescriptor descriptor;
    private final Set<DefaultOperationNode> incoming = new LinkedHashSet<>();
    private final Set<DefaultOperationNode> outgoing = new LinkedHashSet<>();

    public DefaultOperationNode(OperationDescriptor descriptor) {
        this.descriptor = Objects.requireNonNull(descriptor, "descriptor");
    }

    @Override
    public UUID submissionId() {
        return submissionId;
    }

    @Override
    public OperationDescriptor descriptor() {
        return descriptor;
    }

    @Override
    public Set<OperationNode> incoming() {
        return Collections.unmodifiableSet(new LinkedHashSet<OperationNode>(incoming));
    }

    @Override
    public Set<OperationNode> outgoing() {
        return Collections.unmodifiableSet(new LinkedHashSet<OperationNode>(outgoing));
    }

    /** Adds predecessor -> this, maintaining both references. Returns false for an existing link. */
    public boolean addDependency(DefaultOperationNode predecessor) {
        Objects.requireNonNull(predecessor, "predecessor");
        if (incoming.contains(predecessor)) {
            return false;
        }
        if (predecessor == this || reaches(predecessor)) {
            throw new IllegalArgumentException("A runtime dependency must not create a cycle");
        }
        incoming.add(predecessor);
        predecessor.outgoing.add(this);
        return true;
    }

    /** Removes predecessor -> this from both nodes; the coordinator decides when this is safe. */
    public boolean removeDependency(DefaultOperationNode predecessor) {
        Objects.requireNonNull(predecessor, "predecessor");
        if (!incoming.remove(predecessor)) {
            return false;
        }
        predecessor.outgoing.remove(this);
        return true;
    }

    private boolean reaches(DefaultOperationNode target) {
        ArrayDeque<DefaultOperationNode> pending = new ArrayDeque<>();
        Set<DefaultOperationNode> visited = new HashSet<>();
        pending.add(this);
        while (!pending.isEmpty()) {
            DefaultOperationNode node = pending.removeFirst();
            if (node == target) {
                return true;
            }
            if (visited.add(node)) {
                pending.addAll(node.outgoing);
            }
        }
        return false;
    }
}
