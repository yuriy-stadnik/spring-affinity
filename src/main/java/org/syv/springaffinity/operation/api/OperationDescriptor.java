package org.syv.springaffinity.operation.api;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Immutable dependencies resolved for one submission. The resolver must establish that the
 * accesses cover the operation's effects. The scheduler builds live graph edges at registration.
 *
 * @param operation registered operation identity
 * @param accesses resources and access modes resolved for this submission
 * @param prerequisites explicit requirements keyed by earlier submission ID
 */
public record OperationDescriptor(
        OperationId operation,
        Set<ResourceAccess> accesses,
        Map<UUID, RequiredOutcome> prerequisites) {

    public OperationDescriptor {
        Objects.requireNonNull(operation, "operation");
        accesses = Set.copyOf(accesses);
        if (accesses.isEmpty()) {
            throw new IllegalArgumentException("at least one resolved resource access is required");
        }
        prerequisites = Map.copyOf(prerequisites);
    }

    public enum ResourceKind {
        ROW, UNIQUE_KEY, FOREIGN_KEY_REFERENCE, TABLE
    }

    public enum AccessMode {
        READ, ORDERED_READ, WRITE, EXCLUSIVE_LOCK,
        REFERENCE_USE, REFERENCE_RELEASE, REFERENCE_INVALIDATE
    }

    public enum RequiredOutcome {
        AFTER_COMPLETION, AFTER_COMMIT
    }

    /** Associates a concrete resource with its access mode for this submission. */
    public record ResourceAccess(ResourceKey resource, AccessMode mode) {
        public ResourceAccess {
            Objects.requireNonNull(resource, "resource");
            Objects.requireNonNull(mode, "mode");
            boolean referenceMode = switch (mode) {
                case REFERENCE_USE, REFERENCE_RELEASE, REFERENCE_INVALIDATE -> true;
                default -> false;
            };
            if ((resource.kind() == ResourceKind.FOREIGN_KEY_REFERENCE) != referenceMode) {
                throw new IllegalArgumentException("reference resources require a reference access mode");
            }
        }
    }

    /**
     * Identifies a physical resource across DataSource aliases. Key components are canonical values
     * in column order. A foreign key reference identifies the referenced parent table and key.
     * Use empty strings for absent catalog and schema. Table scope uses an empty key name and list.
     */
    public record ResourceKey(
            String physicalDatabase,
            String catalog,
            String schema,
            String table,
            ResourceKind kind,
            String keyName,
            List<String> normalizedComponents) {

        public ResourceKey {
            requireText(physicalDatabase, "physicalDatabase");
            Objects.requireNonNull(catalog, "catalog");
            Objects.requireNonNull(schema, "schema");
            requireText(table, "table");
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(keyName, "keyName");
            normalizedComponents = List.copyOf(normalizedComponents);
            if (kind == ResourceKind.TABLE) {
                if (!keyName.isEmpty() || !normalizedComponents.isEmpty()) {
                    throw new IllegalArgumentException("table scope requires an empty key name and component list");
                }
            } else {
                requireText(keyName, "keyName");
                if (normalizedComponents.isEmpty()) {
                    throw new IllegalArgumentException("key scope requires resolved key components");
                }
            }
        }

        private static void requireText(String value, String label) {
            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException(label + " must not be blank");
            }
        }
    }
}
