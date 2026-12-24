package org.syv.springaffinity.runtime.graph.api;

import java.util.Set;
import java.util.UUID;
import org.syv.springaffinity.operation.api.OperationDescriptor;

/** One submitted operation in the runtime dependency graph. */
public interface OperationNode {
    /** Unique submission identity, distinct from the operation template's OperationId. */
    UUID submissionId();

    OperationDescriptor descriptor();

    /** Immutable snapshot of operations that this operation depends on. */
    Set<OperationNode> incoming();

    /** Immutable snapshot of operations that depend on this operation. */
    Set<OperationNode> outgoing();
}
