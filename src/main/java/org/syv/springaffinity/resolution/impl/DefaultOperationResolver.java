package org.syv.springaffinity.resolution.impl;

import org.syv.springaffinity.dependency.api.DependencyMetadata;
import org.syv.springaffinity.operation.api.OperationDescriptor;
import org.syv.springaffinity.request.api.SchedulingRequest;
import org.syv.springaffinity.resolution.api.OperationResolver;

/** Template for future metadata binding, coverage validation and descriptor construction. */
public final class DefaultOperationResolver implements OperationResolver {
    @Override
    public OperationDescriptor resolve(SchedulingRequest<?, ?> request, DependencyMetadata staticMetadata) {
        throw new UnsupportedOperationException("Operation resolution is not implemented yet");
    }
}
