package org.syv.springaffinity.dependency.collector.jpa.impl;

import jakarta.persistence.*;
import org.syv.springaffinity.dependency.api.DependencyMetadata;
import org.syv.springaffinity.dependency.api.DependencyMetadataCollector;

import java.beans.Introspector;
import java.lang.annotation.Annotation;
import java.lang.reflect.*;
import java.util.*;
import java.util.function.UnaryOperator;

import static org.syv.springaffinity.dependency.api.DependencyMetadata.*;

/**
 * Extracts owning to-one dependencies by reading Jakarta Persistence annotations.
 * Uses the standard JPA metamodel only to discover entity classes, never provider mappings,
 * entity instances, sessions or JDBC. XML and provider-specific mapping overrides are outside
 * this annotation-only contract. Unknown or ambiguous supported mappings fail collection.
 */
public final class JpaAnnotationForeignKeyMetadataCollector implements DependencyMetadataCollector {
    private final List<Class<?>> entityTypes;
    private final String namespace;
    private final String defaultCatalog;
    private final String defaultSchema;
    private final UnaryOperator<String> physicalNames;

    public JpaAnnotationForeignKeyMetadataCollector(EntityManagerFactory factory, String namespace) {
        this(entityTypes(factory), namespace);
    }

    public JpaAnnotationForeignKeyMetadataCollector(Collection<Class<?>> entityTypes, String namespace) {
        this(entityTypes, namespace, "", "", UnaryOperator.identity());
    }

    /**
     * The naming function transforms unquoted logical identifiers, including explicit names.
     * Supply the same rule used by the application; the collector cannot infer provider settings.
     * Quoted identifiers retain their exact spelling. The function must be deterministic.
     */
    public JpaAnnotationForeignKeyMetadataCollector(Collection<Class<?>> entityTypes, String namespace,
                                                    String defaultCatalog, String defaultSchema,
                                                    UnaryOperator<String> physicalNames) {
        if (namespace == null || namespace.isBlank()) throw new IllegalArgumentException("namespace must not be blank");
        this.namespace = namespace;
        this.entityTypes = Objects.requireNonNull(entityTypes, "entityTypes").stream()
                .distinct().sorted(Comparator.comparing(Class::getName)).toList();
        this.defaultCatalog = Objects.requireNonNull(defaultCatalog, "defaultCatalog");
        this.defaultSchema = Objects.requireNonNull(defaultSchema, "defaultSchema");
        this.physicalNames = Objects.requireNonNull(physicalNames, "physicalNames");
        for (var type : this.entityTypes) {
            if (!type.isAnnotationPresent(Entity.class)) throw error(type, "", "missing @Entity annotation");
        }
    }

    private static List<Class<?>> entityTypes(EntityManagerFactory factory) {
        Objects.requireNonNull(factory, "factory");
        if (!factory.isOpen()) throw new IllegalStateException("Cannot discover entities from a closed factory");
        return factory.getMetamodel().getEntities().stream()
                .<Class<?>>map(entity -> entity.getJavaType()).toList();
    }

    @Override public String sourceId() { return "jpa:" + namespace; }

    @Override public DependencyMetadata collect() {
        return new Extraction().collect();
    }

    private record TableName(String catalog, String schema, String name) {}
    private record Property(String path, String name, Class<?> type, AnnotatedElement member,
                            Class<?> declaringType, boolean id, Column column, AssociationOverride override) {
        <A extends Annotation> A annotation(Class<A> type) { return member.getAnnotation(type); }
        boolean association() { return annotation(ManyToOne.class) != null || annotation(OneToOne.class) != null; }
    }
    private record IdColumn(String path, String name) {}
    private record Join(String column, String reference, String table, ForeignKey foreignKey) {}
    private record Reference(TableName table, NodeKind kind, List<String> columns) {}

    private final class Extraction {
        private final Map<Class<?>, List<Property>> properties = new HashMap<>();
        private final Map<Class<?>, List<IdColumn>> ids = new HashMap<>();
        private final Set<Class<?>> resolvingIds = new HashSet<>();
        private final Map<NodeId, Node> nodes = new LinkedHashMap<>();
        private final Map<EdgeId, Edge> edges = new LinkedHashMap<>();

        DependencyMetadata collect() {
            for (var type : entityTypes) {
                for (var property : properties(type)) {
                    if (property.association()) collectAssociation(type, property);
                }
            }
            return new DependencyMetadata(new ArrayList<>(nodes.values()), new ArrayList<>(edges.values()));
        }

        private List<Property> properties(Class<?> entity) {
            return properties.computeIfAbsent(entity, type -> {
                var result = new ArrayList<Property>();
                flatten(type, type, "", access(type, null), false, Map.of(), Map.of(), new HashSet<>(), result);
                return List.copyOf(result);
            });
        }

        private void flatten(Class<?> entity, Class<?> type, String prefix, AccessType inheritedAccess,
                             boolean inheritedId, Map<String, Column> enclosingColumns,
                             Map<String, AssociationOverride> enclosingAssociations, Set<Class<?>> visiting,
                             List<Property> result) {
            if (!visiting.add(type)) throw error(entity, prefix, "recursive embeddable mapping");
            var columns = new HashMap<String, Column>();
            var associations = new HashMap<String, AssociationOverride>();
            for (var level : hierarchy(type)) {
                for (var override : level.getAnnotationsByType(AttributeOverride.class)) columns.put(prefix + override.name(), override.column());
                for (var override : level.getAnnotationsByType(AssociationOverride.class)) associations.put(prefix + override.name(), override);
            }
            columns.putAll(enclosingColumns);
            associations.putAll(enclosingAssociations);
            for (var member : members(type, inheritedAccess)) {
                String name = memberName(member);
                String path = prefix + name;
                Class<?> valueType = memberType(member);
                boolean id = inheritedId || member.isAnnotationPresent(Id.class) || member.isAnnotationPresent(EmbeddedId.class);
                if (member.isAnnotationPresent(Embedded.class) || member.isAnnotationPresent(EmbeddedId.class)
                        || valueType.isAnnotationPresent(Embeddable.class)) {
                    var nestedColumns = new HashMap<String, Column>();
                    var nestedAssociations = new HashMap<String, AssociationOverride>();
                    for (var override : member.getAnnotationsByType(AttributeOverride.class)) nestedColumns.put(path + "." + override.name(), override.column());
                    for (var override : member.getAnnotationsByType(AssociationOverride.class)) nestedAssociations.put(path + "." + override.name(), override);
                    nestedColumns.putAll(columns);
                    nestedAssociations.putAll(associations);
                    AccessType memberAccess = member instanceof Field ? AccessType.FIELD : AccessType.PROPERTY;
                    flatten(entity, valueType, path + ".", access(valueType, memberAccess), id,
                            nestedColumns, nestedAssociations, visiting, result);
                } else if (!member.isAnnotationPresent(OneToMany.class) && !member.isAnnotationPresent(ManyToMany.class)
                        && !member.isAnnotationPresent(ElementCollection.class)) {
                    result.add(new Property(path, name, valueType, member, ((Member) member).getDeclaringClass(), id,
                            columns.getOrDefault(path, member.getAnnotation(Column.class)), associations.get(path)));
                }
            }
            visiting.remove(type);
        }

        private List<IdColumn> primaryKey(Class<?> type) {
            var existing = ids.get(type);
            if (existing != null) return existing;
            if (!resolvingIds.add(type)) throw error(type, "", "cyclic derived identity");
            var result = new ArrayList<IdColumn>();
            for (var property : properties(type)) {
                if (!property.id()) continue;
                if (property.association()) {
                    var joins = joins(type, property, primaryKey(target(type, property)), null);
                    joins.forEach(join -> result.add(new IdColumn(property.path(), join.column())));
                } else {
                    result.add(new IdColumn(property.path(), columnName(property)));
                }
            }
            if (result.isEmpty()) throw error(type, "", "missing @Id or @EmbeddedId mapping");
            for (var property : properties(type)) {
                var mapsId = property.annotation(MapsId.class);
                if (mapsId == null) continue;
                if (!property.association()) throw error(type, property.path(), "@MapsId requires a to-one association");
                var selected = mappedIdColumns(type, property, result);
                var targetIds = primaryKey(target(type, property));
                if (selected.size() != targetIds.size()) throw error(type, property.path(), "@MapsId key size mismatch");
                var explicit = joinAnnotations(property);
                if (explicit.length > 0) {
                    var joined = joins(type, property, targetIds, selected);
                    for (int i = 0; i < selected.size(); i++) {
                        int index = result.indexOf(selected.get(i));
                        result.set(index, new IdColumn(selected.get(i).path(), joined.get(i).column()));
                    }
                }
            }
            ensureDistinct(type, "", result.stream().map(IdColumn::name).toList());
            resolvingIds.remove(type);
            ids.put(type, List.copyOf(result));
            return ids.get(type);
        }

        private List<IdColumn> mappedIdColumns(Class<?> type, Property property, List<IdColumn> all) {
            String value = property.annotation(MapsId.class).value();
            if (value.isEmpty()) return List.copyOf(all);
            // MapsId names an attribute inside the embedded identifier.
            var selected = all.stream().filter(id -> {
                int separator = id.path().indexOf('.');
                String relative = separator < 0 ? id.path() : id.path().substring(separator + 1);
                return relative.equals(value) || relative.startsWith(value + ".");
            }).toList();
            if (selected.isEmpty()) throw error(type, property.path(), "@MapsId names an unknown identifier attribute: " + value);
            return selected;
        }

        private void collectAssociation(Class<?> owner, Property property) {
            Class<?> target = target(owner, property);
            var one = property.annotation(OneToOne.class);
            if (one != null && !one.mappedBy().isEmpty()) {
                var inverseOwner = properties(target).stream().filter(p -> p.path().equals(one.mappedBy())).findFirst()
                        .orElseThrow(() -> error(owner, property.path(), "unresolved mappedBy: " + one.mappedBy()));
                if (inverseOwner.annotation(OneToOne.class) == null
                        || !inverseOwner.annotation(OneToOne.class).mappedBy().isEmpty()
                        || !target(target, inverseOwner).isAssignableFrom(owner)) {
                    throw error(owner, property.path(), "mappedBy does not name a matching owning @OneToOne");
                }
                return;
            }
            var targetIds = primaryKey(target);
            var joinTable = property.override() != null && property.override().joinColumns().length == 0
                    ? property.override().joinTable() : property.annotation(JoinTable.class);
            if (joinTable != null) {
                collectJoinTable(owner, property, target, targetIds, joinTable);
                return;
            }
            List<IdColumn> shared = null;
            if (property.annotation(MapsId.class) != null) shared = mappedIdColumns(owner, property, primaryKey(owner));
            else if (property.member().getAnnotationsByType(PrimaryKeyJoinColumn.class).length > 0) shared = primaryKey(owner);
            var joins = joins(owner, property, targetIds, shared);
            var reference = reference(target, joins);
            var table = associationTable(owner, property, joins);
            emit(owner, property.path(), table, reference, joins, constraint(property, joins),
                    Map.of("optional", List.of(Boolean.toString(one != null ? one.optional() : property.annotation(ManyToOne.class).optional()))));
            var ownerId = entity(owner);
            var targetId = entity(target);
            edge(ownerId, table(table), EdgeKind.MAPS_TO, property.path(), Map.of());
            edge(targetId, table(reference.table()), EdgeKind.MAPS_TO, "reference:" + property.path(), Map.of());
            edge(ownerId, targetId, EdgeKind.ASSOCIATION, property.path(), Map.of("owningSide", List.of("true"),
                    "propertyPath", List.of(property.path()), "joinColumns", physical(joins.stream().map(Join::column).toList()),
                    "referencedColumns", physical(reference.columns())));
            collectSecondaryOwner(owner, property, table);
        }

        private Class<?> target(Class<?> owner, Property property) {
            var many = property.annotation(ManyToOne.class);
            var one = property.annotation(OneToOne.class);
            if (many != null && one != null) throw error(owner, property.path(), "conflicting association annotations");
            Class<?> explicit = many != null ? many.targetEntity() : one.targetEntity();
            Class<?> target = explicit == void.class ? property.type() : explicit;
            if (!entityTypes.contains(target)) throw error(owner, property.path(), "target is not a registered entity: " + target.getName());
            return target;
        }

        private JoinColumn[] joinAnnotations(Property property) {
            return property.override() == null ? property.member().getAnnotationsByType(JoinColumn.class) : property.override().joinColumns();
        }

        private List<Join> joins(Class<?> owner, Property property, List<IdColumn> targetIds, List<IdColumn> shared) {
            var annotations = joinAnnotations(property);
            var pkJoins = property.member().getAnnotationsByType(PrimaryKeyJoinColumn.class);
            if (annotations.length > 0 && pkJoins.length > 0) throw error(owner, property.path(), "both JoinColumn and PrimaryKeyJoinColumn");
            if (pkJoins.length > 0) {
                if (property.annotation(OneToOne.class) == null) throw error(owner, property.path(), "primary-key join requires @OneToOne");
                return primaryJoins(owner, property.path(), pkJoins, shared, targetIds);
            }
            if (shared != null && shared.size() != targetIds.size()) throw error(owner, property.path(), "shared primary-key size mismatch");
            return columnJoins(owner, property.path(), annotations, targetIds,
                    shared == null ? null : shared.stream().map(IdColumn::name).toList(), property.name());
        }

        private List<Join> columnJoins(Class<?> owner, String path, JoinColumn[] annotations, List<IdColumn> targetIds,
                                      List<String> defaultColumns, String prefix) {
            if (annotations.length == 0) {
                if (targetIds.size() > 1 && defaultColumns == null) throw error(owner, path, "composite FK requires explicit @JoinColumns");
                var result = new ArrayList<Join>();
                for (int i = 0; i < targetIds.size(); i++) {
                    String reference = targetIds.get(i).name();
                    result.add(new Join(defaultColumns == null ? prefix + "_" + unquote(reference) : defaultColumns.get(i), reference, "", null));
                }
                return result;
            }
            var result = new ArrayList<Join>();
            for (int i = 0; i < annotations.length; i++) {
                var join = annotations[i];
                if (join.referencedColumnName().isEmpty() && targetIds.size() != 1) throw error(owner, path, "composite join requires referencedColumnName");
                String reference = join.referencedColumnName().isEmpty() ? targetIds.getFirst().name() : join.referencedColumnName();
                String fallback = prefix + "_" + unquote(reference);
                if (defaultColumns != null) {
                    int index = -1;
                    for (int j = 0; j < targetIds.size(); j++) if (sameName(reference, targetIds.get(j).name())) index = j;
                    if (index < 0 || defaultColumns.size() != targetIds.size()) throw error(owner, path, "shared key references a non-ID column");
                    fallback = defaultColumns.get(index);
                }
                result.add(new Join(or(join.name(), fallback), reference, join.table(), join.foreignKey()));
            }
            ensureDistinct(owner, path, result.stream().map(Join::column).toList());
            ensureDistinct(owner, path, result.stream().map(Join::reference).toList());
            // Preserve pairing and use a stable key order independent of annotation declaration order.
            if (sameColumns(result.stream().map(Join::reference).toList(), targetIds.stream().map(IdColumn::name).toList())) {
                result.sort(Comparator.comparingInt(join -> indexOf(targetIds, join.reference())));
            }
            return result;
        }

        private List<Join> primaryJoins(Class<?> owner, String path, PrimaryKeyJoinColumn[] annotations,
                                        List<IdColumn> source, List<IdColumn> target) {
            if (source == null || source.size() != target.size() || (annotations.length != 0 && annotations.length != target.size()))
                throw error(owner, path, "primary-key join size mismatch");
            var result = new ArrayList<Join>();
            for (int i = 0; i < target.size(); i++) {
                var annotation = annotations.length == 0 ? null : annotations[i];
                result.add(new Join(annotation == null ? source.get(i).name() : or(annotation.name(), source.get(i).name()),
                        annotation == null ? target.get(i).name() : or(annotation.referencedColumnName(), target.get(i).name()),
                        "", annotation == null ? null : annotation.foreignKey()));
            }
            return result;
        }

        private Reference reference(Class<?> target, List<Join> joins) {
            var names = joins.stream().map(Join::reference).toList();
            var pk = primaryKey(target).stream().map(IdColumn::name).toList();
            if (sameColumns(names, pk)) return new Reference(primaryTable(target), NodeKind.PRIMARY_KEY, names);
            var tables = new HashSet<TableName>();
            for (String name : names) {
                var matches = properties(target).stream().filter(p -> !p.association() && sameName(columnName(p), name)).toList();
                if (matches.size() != 1) throw error(target, "", "unknown or ambiguous referenced column: " + name);
                var property = matches.getFirst();
                tables.add(property.column() == null || property.column().table().isEmpty()
                        ? primaryTable(target) : secondaryTable(target, property.column().table()));
            }
            if (tables.size() != 1) throw error(target, "", "referenced columns span multiple tables");
            return new Reference(tables.iterator().next(), NodeKind.UNIQUE_KEY, names);
        }

        private TableName associationTable(Class<?> owner, Property property, List<Join> joins) {
            var names = joins.stream().map(Join::table).distinct().toList();
            if (names.size() != 1) throw error(owner, property.path(), "join columns span multiple tables");
            return names.getFirst().isEmpty() ? primaryTable(owner) : secondaryTable(owner, names.getFirst());
        }

        private void collectJoinTable(Class<?> owner, Property property, Class<?> target, List<IdColumn> targetIds, JoinTable annotation) {
            var ownerTable = primaryTable(owner);
            var targetTable = primaryTable(target);
            var table = new TableName(or(annotation.catalog(), defaultCatalog), or(annotation.schema(), defaultSchema),
                    or(annotation.name(), unquote(ownerTable.name()) + "_" + unquote(targetTable.name())));
            var inverse = columnJoins(owner, property.path(), annotation.inverseJoinColumns(), targetIds, null, property.name());
            var ownerJoins = columnJoins(owner, property.path(), annotation.joinColumns(), primaryKey(owner), null, entityName(owner));
            var reference = reference(target, inverse);
            var ownerReference = reference(owner, ownerJoins);
            emit(owner, property.path(), table, reference, inverse, chooseConstraint(annotation.inverseForeignKey(), inverse), Map.of());
            emit(owner, property.path() + ".$owner", table, ownerReference, ownerJoins,
                    chooseConstraint(annotation.foreignKey(), ownerJoins), Map.of("joinRole", List.of("OWNER")));
            edge(entity(owner), table(table), EdgeKind.JOIN_TABLE, property.path(), Map.of());
            edge(entity(target), table(reference.table()), EdgeKind.MAPS_TO, property.path(), Map.of());
            edge(entity(owner), table(ownerReference.table()), EdgeKind.MAPS_TO, "owner:" + property.path(), Map.of());
            edge(entity(owner), entity(target), EdgeKind.ASSOCIATION, property.path(), Map.of("owningSide", List.of("true")));
        }

        private void collectSecondaryOwner(Class<?> owner, Property property, TableName table) {
            if (table.equals(primaryTable(owner))) return;
            var secondary = secondaryTables(owner).stream().filter(t -> t.name().equals(table.name())).findFirst().orElseThrow();
            var pk = primaryKey(owner);
            var joins = primaryJoins(owner, property.path(), secondary.pkJoinColumns(), pk, pk);
            emit(owner, property.path() + ".$owner", table, new Reference(primaryTable(owner), NodeKind.PRIMARY_KEY,
                    joins.stream().map(Join::reference).toList()), joins, chooseConstraint(secondary.foreignKey(), joins), Map.of("joinRole", List.of("OWNER")));
        }

        private ConstraintMode constraint(Property property, List<Join> joins) {
            ForeignKey group = property.override() == null ? null : property.override().foreignKey();
            var joinColumns = property.annotation(JoinColumns.class);
            if (group == null && joinColumns != null) group = joinColumns.foreignKey();
            var primary = property.annotation(PrimaryKeyJoinColumns.class);
            if (group == null && primary != null) group = primary.foreignKey();
            return chooseConstraint(group, joins);
        }

        private ConstraintMode chooseConstraint(ForeignKey group, List<Join> joins) {
            var modes = new HashSet<ConstraintMode>();
            if (group != null && group.value() != ConstraintMode.PROVIDER_DEFAULT) modes.add(group.value());
            for (var join : joins) if (join.foreignKey() != null && join.foreignKey().value() != ConstraintMode.PROVIDER_DEFAULT) modes.add(join.foreignKey().value());
            if (modes.size() > 1) throw new IllegalArgumentException("Conflicting @ForeignKey constraint modes");
            return modes.isEmpty() ? ConstraintMode.PROVIDER_DEFAULT : modes.iterator().next();
        }

        private void emit(Class<?> owner, String path, TableName source, Reference target, List<Join> joins,
                          ConstraintMode mode, Map<String, List<String>> extra) {
            var table = table(source);
            var referenced = table(target.table());
            String role = owner.getName() + "." + path;
            var key = NodeId.key(NodeKind.FOREIGN_KEY, table, "jpa:" + role);
            var parent = NodeId.key(target.kind(), referenced, "jpa:columns:" + encode(physical(target.columns())));
            var attributes = new LinkedHashMap<String, List<String>>();
            attributes.put("columns", physical(joins.stream().map(Join::column).toList()));
            attributes.put("referencedColumns", physical(target.columns()));
            attributes.put("propertyPath", List.of(path));
            attributes.put("evidence", List.of("JPA_ANNOTATIONS"));
            attributes.put("constraintMode", List.of(mode.name()));
            if (mode != ConstraintMode.PROVIDER_DEFAULT) attributes.put("constraintDeclared", List.of(Boolean.toString(mode == ConstraintMode.CONSTRAINT)));
            attributes.putAll(extra);
            add(new Node(key, attributes));
            add(new Node(parent, Map.of("columns", physical(target.columns()))));
            edge(key, table, EdgeKind.KEY_OF, role, Map.of());
            edge(key, parent, EdgeKind.REFERENCES, role, Map.of());
            edge(parent, referenced, EdgeKind.KEY_OF, "columns", Map.of());
        }

        private NodeId entity(Class<?> type) {
            var id = new NodeId(NodeKind.ENTITY, namespace, type.getName());
            add(new Node(id, Map.of()));
            return id;
        }
        private NodeId table(TableName table) {
            var id = NodeId.table(namespace, physical(table.catalog()), physical(table.schema()), physical(table.name()));
            add(new Node(id, Map.of()));
            return id;
        }
        private void add(Node node) {
            var previous = nodes.putIfAbsent(node.id(), node);
            if (previous != null && !previous.equals(node)) throw new IllegalArgumentException("Conflicting annotation metadata: " + node.id());
        }
        private void edge(NodeId from, NodeId to, EdgeKind kind, String qualifier, Map<String, List<String>> attributes) {
            var edge = new Edge(from, to, kind, qualifier, attributes);
            var previous = edges.putIfAbsent(edge.id(), edge);
            if (previous != null && !previous.equals(edge)) throw new IllegalArgumentException("Conflicting annotation edge: " + edge.id());
        }
    }

    private TableName primaryTable(Class<?> type) {
        Class<?> root = hierarchy(type).stream().filter(t -> t.isAnnotationPresent(Entity.class)).findFirst().orElse(type);
        var inheritance = root.getAnnotation(Inheritance.class);
        if (root != type || inheritance != null) {
            var strategy = inheritance == null ? InheritanceType.SINGLE_TABLE : inheritance.strategy();
            if (strategy != InheritanceType.SINGLE_TABLE) throw error(type, "", "only SINGLE_TABLE entity inheritance is supported; declare a mapping adapter for " + strategy);
            type = root;
        }
        var table = type.getAnnotation(Table.class);
        return new TableName(table == null ? defaultCatalog : or(table.catalog(), defaultCatalog),
                table == null ? defaultSchema : or(table.schema(), defaultSchema),
                table == null ? entityName(type) : or(table.name(), entityName(type)));
    }

    private List<SecondaryTable> secondaryTables(Class<?> type) {
        return hierarchy(type).stream().flatMap(t -> Arrays.stream(t.getAnnotationsByType(SecondaryTable.class))).toList();
    }
    private TableName secondaryTable(Class<?> owner, String name) {
        if (sameName(primaryTable(owner).name(), name)) return primaryTable(owner);
        var table = secondaryTables(owner).stream().filter(t -> sameName(t.name(), name)).findFirst()
                .orElseThrow(() -> error(owner, "", "unknown secondary table: " + name));
        return new TableName(or(table.catalog(), defaultCatalog), or(table.schema(), defaultSchema), table.name());
    }
    private static String entityName(Class<?> type) { return or(type.getAnnotation(Entity.class).name(), type.getSimpleName()); }
    private static String columnName(Property property) { return property.column() == null ? property.name() : or(property.column().name(), property.name()); }

    private static List<Class<?>> hierarchy(Class<?> type) {
        var levels = new ArrayList<Class<?>>();
        for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
            if (current == type || current.isAnnotationPresent(Entity.class) || current.isAnnotationPresent(MappedSuperclass.class)) levels.add(current);
        }
        Collections.reverse(levels);
        return levels;
    }

    private static AccessType access(Class<?> type, AccessType fallback) {
        var explicit = type.getDeclaredAnnotation(Access.class);
        if (explicit != null) return explicit.value();
        var inferred = new HashSet<AccessType>();
        for (var level : hierarchy(type)) {
            if (level.isAnnotationPresent(Access.class)) continue;
            for (var field : level.getDeclaredFields()) if (field.isAnnotationPresent(Id.class) || field.isAnnotationPresent(EmbeddedId.class)) inferred.add(AccessType.FIELD);
            for (var method : level.getDeclaredMethods()) if (method.isAnnotationPresent(Id.class) || method.isAnnotationPresent(EmbeddedId.class)) inferred.add(AccessType.PROPERTY);
        }
        if (inferred.size() > 1) throw error(type, "", "ambiguous field/property access; specify @Access");
        if (!inferred.isEmpty()) return inferred.iterator().next();
        if (fallback != null) return fallback;
        for (var level : hierarchy(type)) if (level.isAnnotationPresent(Access.class)) return level.getAnnotation(Access.class).value();
        throw error(type, "", "cannot determine JPA access without @Id, @EmbeddedId or @Access");
    }

    private static List<AnnotatedElement> members(Class<?> type, AccessType inheritedAccess) {
        var result = new TreeMap<String, AnnotatedElement>();
        for (var level : hierarchy(type)) {
            AccessType mode = level.isAnnotationPresent(Access.class) ? level.getAnnotation(Access.class).value() : inheritedAccess;
            var local = new TreeMap<String, AnnotatedElement>();
            for (var field : level.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) continue;
                var override = field.getAnnotation(Access.class);
                if (mode == AccessType.FIELD || (override != null && override.value() == AccessType.FIELD)) local.put(field.getName(), field);
            }
            for (var method : level.getDeclaredMethods()) {
                if (!getter(method)) continue;
                var override = method.getAnnotation(Access.class);
                if (mode == AccessType.PROPERTY || (override != null && override.value() == AccessType.PROPERTY)) local.put(memberName(method), method);
            }
            // Explicit attribute access wins over the default member with the same property name.
            for (var field : level.getDeclaredFields()) if (field.isAnnotationPresent(Access.class) && field.getAnnotation(Access.class).value() == AccessType.FIELD) local.put(field.getName(), field);
            local.forEach((name, member) -> {
                if (member.isAnnotationPresent(Transient.class) || (member instanceof Field field && Modifier.isTransient(field.getModifiers()))) result.remove(name);
                else result.put(name, member);
            });
        }
        return List.copyOf(result.values());
    }
    private static boolean getter(Method method) {
        return !Modifier.isStatic(method.getModifiers()) && !method.isBridge() && !method.isSynthetic()
                && method.getParameterCount() == 0 && method.getReturnType() != void.class
                && ((method.getName().startsWith("get") && method.getName().length() > 3)
                || (method.getName().startsWith("is") && method.getName().length() > 2 && method.getReturnType() == boolean.class));
    }
    private static String memberName(AnnotatedElement member) {
        if (member instanceof Field field) return field.getName();
        String name = ((Method) member).getName();
        return Introspector.decapitalize(name.substring(name.startsWith("is") ? 2 : 3));
    }
    private static Class<?> memberType(AnnotatedElement member) { return member instanceof Field f ? f.getType() : ((Method) member).getReturnType(); }
    private static String or(String value, String fallback) { return value.isEmpty() ? fallback : value; }
    private static boolean sameName(String a, String b) { return unquote(a).equals(unquote(b)); }
    private static boolean sameColumns(List<String> a, List<String> b) { return a.size() == b.size() && a.stream().map(JpaAnnotationForeignKeyMetadataCollector::unquote).collect(java.util.stream.Collectors.toSet()).equals(b.stream().map(JpaAnnotationForeignKeyMetadataCollector::unquote).collect(java.util.stream.Collectors.toSet())); }
    private static int indexOf(List<IdColumn> ids, String name) { for (int i = 0; i < ids.size(); i++) if (sameName(ids.get(i).name(), name)) return i; return -1; }
    private static void ensureDistinct(Class<?> owner, String path, List<String> names) {
        if (new HashSet<>(names.stream().map(JpaAnnotationForeignKeyMetadataCollector::unquote).toList()).size() != names.size()) throw error(owner, path, "duplicate join/key columns");
    }
    private String physical(String name) {
        if (name.isEmpty()) return "";
        String value = quoted(name) ? unquote(name) : physicalNames.apply(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Naming strategy returned an empty identifier for " + name);
        return value;
    }
    private List<String> physical(List<String> names) { return names.stream().map(this::physical).toList(); }
    private static boolean quoted(String name) { return name.length() >= 2 && name.startsWith("\"") && name.endsWith("\""); }
    private static String unquote(String name) { return quoted(name) ? name.substring(1, name.length() - 1).replace("\"\"", "\"") : name; }
    private static String encode(List<String> columns) { var result = new StringBuilder(); columns.forEach(c -> result.append(c.length()).append(':').append(c)); return result.toString(); }
    private static IllegalArgumentException error(Class<?> owner, String path, String message) { return new IllegalArgumentException("JPA annotation mapping " + owner.getName() + (path.isEmpty() ? "" : "." + path) + ": " + message); }
}
