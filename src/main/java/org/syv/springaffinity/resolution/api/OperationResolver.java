package org.syv.springaffinity.resolution.api;

import org.syv.springaffinity.dependency.api.DependencyMetadata;
import org.syv.springaffinity.operation.api.OperationDescriptor;
import org.syv.springaffinity.request.api.SchedulingRequest;

/** Future request binding and access resolution against a selected static snapshot. */
public interface OperationResolver {
    OperationDescriptor resolve(SchedulingRequest<?, ?> request, DependencyMetadata staticMetadata);
}
