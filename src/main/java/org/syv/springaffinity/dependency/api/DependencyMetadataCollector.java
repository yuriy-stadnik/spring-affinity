package org.syv.springaffinity.dependency.api;

/**
 * Adapter boundary for JPA/provider mappings, JDBC schema, Spring transaction attributes,
 * explicit access declarations, and configured capacity. Implementations own their resources.
 * Collection must finish before publishing a graph; failures must not return partial metadata.
 */
public interface DependencyMetadataCollector {
    String sourceId();

    DependencyMetadata collect();
}
