package org.syv.springaffinity.dependency.collector.jpa.impl;

import jakarta.persistence.*;
import org.junit.jupiter.api.Test;
import org.syv.springaffinity.dependency.api.DependencyMetadataCollector;
import org.syv.springaffinity.dependency.impl.StaticDependencyGraph;

import java.io.Serializable;
import java.util.List;
import java.util.Set;
import java.lang.reflect.Proxy;
import jakarta.persistence.metamodel.EntityType;
import jakarta.persistence.metamodel.Metamodel;

import static org.junit.jupiter.api.Assertions.*;
import static org.syv.springaffinity.dependency.api.DependencyMetadata.*;

class JpaAnnotationForeignKeyMetadataCollectorTests {
    @Test
    void collectsExplicitAndDefaultJoinsAndKeepsPathsDistinctWithoutDatabaseAccess() {
        withEntities(entityTypes -> {
            DependencyMetadataCollector collector = collector(entityTypes);
            var metadata = collector.collect();
            var graph = StaticDependencyGraph.collect(List.of(collector));
            assertEquals("jpa:primary", collector.sourceId());
            assertEquals(metadata, collector.collect());
            assertForeignKey(graph, "customer", "orders", List.of("customer_id"), "customers", List.of("id"));
            assertForeignKey(graph, "alternate", "orders", List.of("alternate_id"), "customers", List.of("id"));
            assertForeignKey(graph, "byCode", "orders", List.of("customer_code"), "customers", List.of("code"));
            assertEquals(3, foreignKeys(graph).size());
            assertThrows(UnsupportedOperationException.class, () -> metadata.nodes().clear());
        }, Customer.class, Order.class);
    }

    @Test
    void owningOneToOneProducesOneForeignKeyAndInverseSideDoesNotReverseIt() {
        withEntities(entityTypes -> {
            var graph = graph(entityTypes);
            assertForeignKey(graph, "person", "profiles", List.of("person_id"), "people", List.of("id"));
            assertEquals(1, foreignKeys(graph).size());
        }, Person.class, Profile.class);
    }

    @Test
    void resolvesPropertyAccessInheritedMappingsAndEmbeddedAssociationOverrides() {
        withEntities(entityTypes -> {
            var graph = graph(entityTypes);
            assertForeignKey(graph, "customer", "property_orders", List.of("owner_id"), "customers", List.of("id"));
            assertForeignKey(graph, "inheritedCustomer", "embedded_orders", List.of("inherited_id"), "customers", List.of("id"));
            assertForeignKey(graph, "contact.customer", "embedded_orders", List.of("overridden_id"), "customers", List.of("id"));
            assertEquals(3, foreignKeys(graph).size());
        }, Customer.class, PropertyOrder.class, EmbeddedOrder.class);
    }

    @Test
    void resolvesCompositeJoinColumnsAndSharedPrimaryKey() {
        withEntities(entityTypes -> {
            var graph = graph(entityTypes);
            var fk = foreignKeys(graph).stream().filter(n -> n.attributes().get("propertyPath").equals(List.of("parent"))).findFirst().orElseThrow();
            var columns = fk.attributes().get("columns");
            var referenced = fk.attributes().get("referencedColumns");
            assertEquals(2, columns.size());
            assertEquals("parent_tenant", columns.get(referenced.indexOf("tenant")));
            assertEquals("parent_number", columns.get(referenced.indexOf("number")));
            assertForeignKey(graph, "customer", "shared_details", List.of("id"), "customers", List.of("id"));
            assertEquals(2, foreignKeys(graph).size());
        }, CompositeParent.class, CompositeChild.class, Customer.class, SharedDetails.class);
    }

    @Test
    void keepsMappingDependencyWhenDdlForeignKeyIsDisabled() {
        withEntities(entityTypes -> {
            var graph = graph(entityTypes);
            assertForeignKey(graph, "customer", "unconstrained_orders", List.of("customer_id"), "customers", List.of("id"));
            assertEquals(List.of("false"), foreignKeys(graph).getFirst().attributes().get("constraintDeclared"));
            assertEquals(List.of("JPA_ANNOTATIONS"), foreignKeys(graph).getFirst().attributes().get("evidence"));
        }, Customer.class, UnconstrainedOrder.class);
    }

    @Test
    void handlesSelfReferencesAndEmptyPersistenceUnits() {
        withEntities(entityTypes -> assertEquals(1, foreignKeys(graph(entityTypes)).size()), TreeNode.class);
        withEntities(entityTypes -> assertTrue(collector(entityTypes).collect().nodes().isEmpty()));
    }

    @Test
    void resolvesPrimaryKeyJoinColumnsAndIdClassAssociations() {
        withEntities(entityTypes -> {
            var graph = graph(entityTypes);
            assertForeignKey(graph, "customer", "pk_details", List.of("id"), "customers", List.of("id"));
            assertForeignKey(graph, "owner", "id_orders", List.of("owner_id"), "customers", List.of("id"));
            assertEquals(2, foreignKeys(graph).size(), () -> foreignKeys(graph).toString());
        }, Customer.class, PrimaryKeyDetails.class, IdOrder.class);
    }

    @Test
    void resolvesSecondaryTableJoins() {
        withEntities(entityTypes -> {
            assertForeignKey(graph(entityTypes), "customer", "order_extra", List.of("customer_id"), "customers", List.of("id"));
        }, Customer.class, SecondaryOrder.class);
    }

    @Test
    void collectsBothForeignKeysOfToOneJoinTables() {
        withEntities(entityTypes -> {
            var graph = graph(entityTypes);
            assertForeignKey(graph, "customer", "order_customer", List.of("customer_id"), "customers", List.of("id"));
            assertForeignKey(graph, "customer.$owner", "order_customer", List.of("order_id"), "join_orders", List.of("id"));
            assertEquals(2, foreignKeys(graph).size());
        }, Customer.class, JoinOrder.class);
        withEntities(entityTypes -> {
            var graph = graph(entityTypes);
            assertForeignKey(graph, "customer", "detail_customer", List.of("customer_id"), "customers", List.of("id"));
            assertForeignKey(graph, "customer.$owner", "detail_customer", List.of("detail_id"), "join_details", List.of("id"));
            assertEquals(2, foreignKeys(graph).size());
        }, Customer.class, JoinDetails.class);
    }

    @Test
    void preservesQuotedNamesAndAppliesPhysicalNamingStrategy() {
        withEntities(entityTypes -> {
            var graph = graph(entityTypes);
            assertForeignKey(graph, "customer", "Order.Detail", List.of("Customer.Id"), "customers", List.of("id"));
            assertForeignKey(graph, "namedCustomer", "named_orders", List.of("customer_ref"), "customers", List.of("id"));
        }, Customer.class, QuotedOrder.class, NamedOrder.class);
    }

    @Test
    void rejectsUnresolvedReferencesWithoutPublishingPartialMetadata() {
        withEntities(entityTypes -> {
            var failure = assertThrows(IllegalArgumentException.class, () -> graph(entityTypes));
            assertTrue(failure.getMessage().contains("referenced column"));
        }, Customer.class, InvalidOrder.class);
    }

    @Test
    void rejectsInvalidNamespacesAndUnregisteredTargets() {
        withEntities(entityTypes -> {
            assertThrows(IllegalArgumentException.class, () -> new JpaAnnotationForeignKeyMetadataCollector(entityTypes, " "));
        });
        assertThrows(IllegalArgumentException.class, () -> graph(List.of(Order.class)));
    }

    @Test
    void discoversClassesThroughStandardJpaWithoutUnwrappingOrOpeningResources() {
        var customer = proxy(EntityType.class, method -> {
            if (method.equals("getJavaType")) return Customer.class;
            throw new AssertionError("Unexpected entity metadata call: " + method);
        });
        var order = proxy(EntityType.class, method -> {
            if (method.equals("getJavaType")) return Order.class;
            if (method.equals("hashCode")) return 2;
            if (method.equals("equals")) return false;
            throw new AssertionError("Unexpected entity metadata call: " + method);
        });
        var metamodel = proxy(Metamodel.class, method -> {
            if (method.equals("getEntities")) return new java.util.LinkedHashSet<>(List.of(customer, order));
            throw new AssertionError("Unexpected metamodel call: " + method);
        });
        var factory = proxy(EntityManagerFactory.class, method -> switch (method) {
            case "isOpen" -> true;
            case "getMetamodel" -> metamodel;
            default -> throw new AssertionError("Provider/resource access is forbidden: " + method);
        });
        var fromFactory = new JpaAnnotationForeignKeyMetadataCollector(factory, "primary").collect();
        assertEquals(new JpaAnnotationForeignKeyMetadataCollector(List.of(Order.class, Customer.class), "primary").collect(), fromFactory);
    }

    @Test
    void reportsProviderDefaultConstraintModeWithoutClaimingEnforcement() {
        var graph = graph(List.of(Customer.class, Order.class));
        assertTrue(foreignKeys(graph).stream().allMatch(n -> n.attributes().get("constraintMode").equals(List.of("PROVIDER_DEFAULT"))));
        assertTrue(foreignKeys(graph).stream().noneMatch(n -> n.attributes().containsKey("constraintDeclared")));
    }

    @Test
    void appliesAttributeAccessAndIdentifierOverrides() {
        var graph = graph(List.of(Customer.class, MixedAccessOrder.class, OverriddenParent.class, OverriddenChild.class));
        assertForeignKey(graph, "customer", "mixed_orders", List.of("getter_customer"), "customers", List.of("id"));
        assertForeignKey(graph, "parent", "override_children", List.of("parent_key"), "override_parents", List.of("custom_key"));
    }

    @Test
    void resolvesPartialMapsIdWhenTheEntityIsAlsoReferenced() {
        var graph = graph(List.of(Customer.class, DerivedOrder.class, DerivedChild.class));
        assertForeignKey(graph, "customer", "derived_orders", List.of("customer_fk"), "customers", List.of("id"));
        assertForeignKey(graph, "order", "derived_children", List.of("order_customer", "order_sequence"),
                "derived_orders", List.of("customer_fk", "sequence"));
    }

    @Test
    void rejectsAmbiguousAccessMissingCompositeJoinsAndBadMappedBy() {
        assertThrows(IllegalArgumentException.class, () -> graph(List.of(Customer.class, AmbiguousOrder.class)));
        assertThrows(IllegalArgumentException.class, () -> graph(List.of(CompositeParent.class, ImplicitCompositeChild.class)));
        assertThrows(IllegalArgumentException.class, () -> graph(List.of(Customer.class, InvalidInverse.class)));
    }

    private static <T> T proxy(Class<T> type, java.util.function.Function<String, Object> calls) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (instance, method, arguments) -> method.getName().equals("hashCode") ? System.identityHashCode(instance)
                        : method.getName().equals("equals") ? instance == arguments[0] : calls.apply(method.getName())));
    }

    private static StaticDependencyGraph graph(List<Class<?>> entityTypes) {
        return StaticDependencyGraph.collect(List.of(collector(entityTypes)));
    }

    private static List<Node> foreignKeys(StaticDependencyGraph graph) {
        return graph.nodes().values().stream().filter(n -> n.id().kind() == NodeKind.FOREIGN_KEY).toList();
    }

    private static void assertForeignKey(StaticDependencyGraph graph, String path, String childTable,
                                         List<String> columns, String parentTable, List<String> referenced) {
        var fk = foreignKeys(graph).stream().filter(n -> n.attributes().get("propertyPath").equals(List.of(path))).findFirst().orElseThrow();
        assertEquals(columns, fk.attributes().get("columns"));
        assertEquals(referenced, fk.attributes().get("referencedColumns"));
        assertTrue(graph.outgoing(fk.id()).stream().anyMatch(e -> e.kind() == EdgeKind.KEY_OF
                && e.to().equals(NodeId.table("primary", "", "app", childTable))));
        var target = graph.outgoing(fk.id()).stream().filter(e -> e.kind() == EdgeKind.REFERENCES).findFirst().orElseThrow().to();
        assertEquals(referenced, graph.node(target).orElseThrow().attributes().get("columns"));
        assertTrue(graph.outgoing(target).stream().anyMatch(e -> e.kind() == EdgeKind.KEY_OF
                && e.to().equals(NodeId.table("primary", "", "app", parentTable))));
    }

    private static JpaAnnotationForeignKeyMetadataCollector collector(List<Class<?>> entities) {
        return new JpaAnnotationForeignKeyMetadataCollector(entities, "primary", "", "app",
                name -> name.replaceAll("([a-z0-9])([A-Z])", "$1_$2").toLowerCase(java.util.Locale.ROOT));
    }

    private static void withEntities(java.util.function.Consumer<List<Class<?>>> check, Class<?>... entities) {
        check.accept(List.of(entities));
    }

    @Entity @Table(name = "customers")
    static class Customer { @Id Long id; @Column(unique = true) String code; }
    @Entity @Table(name = "orders")
    static class Order {
        @Id Long id;
        @ManyToOne @JoinColumn(name = "customer_id") Customer customer;
        @ManyToOne Customer alternate;
        @ManyToOne @JoinColumn(name = "customer_code", referencedColumnName = "code") Customer byCode;
    }
    @Entity @Table(name = "people")
    static class Person { @Id Long id; @OneToOne(mappedBy = "person") Profile profile; }
    @Entity @Table(name = "profiles")
    static class Profile { @Id Long id; @OneToOne @JoinColumn(name = "person_id") Person person; }
    @Entity @Table(name = "property_orders") @Access(AccessType.PROPERTY)
    static class PropertyOrder {
        private Long id; private Customer customer;
        @Id public Long getId() { return id; }
        public void setId(Long id) { this.id = id; }
        @ManyToOne @JoinColumn(name = "owner_id") public Customer getCustomer() { return customer; }
        public void setCustomer(Customer customer) { this.customer = customer; }
    }
    @MappedSuperclass
    static class BaseOrder { @Id Long id; @ManyToOne @JoinColumn(name = "inherited_id") Customer inheritedCustomer; }
    @Embeddable
    static class Contact { @ManyToOne Customer customer; }
    @Entity @Table(name = "embedded_orders")
    static class EmbeddedOrder extends BaseOrder {
        @Embedded @AssociationOverride(name = "customer", joinColumns = @JoinColumn(name = "overridden_id")) Contact contact;
    }
    @Embeddable
    static class ParentId implements Serializable { Long tenant; Long number; }
    @Entity @Table(name = "composite_parents")
    static class CompositeParent { @EmbeddedId ParentId id; }
    @Entity @Table(name = "composite_children")
    static class CompositeChild {
        @Id Long id;
        @ManyToOne @JoinColumns({@JoinColumn(name = "parent_number", referencedColumnName = "number"),
                @JoinColumn(name = "parent_tenant", referencedColumnName = "tenant")}) CompositeParent parent;
    }
    @Entity @Table(name = "shared_details")
    static class SharedDetails { @Id Long id; @OneToOne @MapsId @JoinColumn(name = "id") Customer customer; }
    @Entity @Table(name = "unconstrained_orders")
    static class UnconstrainedOrder {
        @Id Long id;
        @ManyToOne @JoinColumn(name = "customer_id", foreignKey = @ForeignKey(ConstraintMode.NO_CONSTRAINT)) Customer customer;
    }
    @Entity @Table(name = "pk_details")
    static class PrimaryKeyDetails { @Id Long id; @OneToOne @PrimaryKeyJoinColumn Customer customer; }
    static class OrderId implements Serializable { Long owner; Long number; }
    @Entity @Table(name = "id_orders") @IdClass(OrderId.class)
    static class IdOrder {
        @Id @ManyToOne @JoinColumn(name = "owner_id") Customer owner;
        @Id Long number;
    }
    @Entity @Table(name = "secondary_orders") @SecondaryTable(name = "order_extra")
    static class SecondaryOrder {
        @Id Long id;
        @ManyToOne @JoinColumn(name = "customer_id", table = "order_extra") Customer customer;
    }
    @Entity @Table(name = "invalid_orders")
    static class InvalidOrder {
        @Id Long id;
        @ManyToOne @JoinColumn(name = "customer_id", referencedColumnName = "missing") Customer customer;
    }
    @Entity @Table(name = "join_orders")
    static class JoinOrder {
        @Id Long id;
        @ManyToOne @JoinTable(name = "order_customer", joinColumns = @JoinColumn(name = "order_id"),
                inverseJoinColumns = @JoinColumn(name = "customer_id")) Customer customer;
    }
    @Entity @Table(name = "join_details")
    static class JoinDetails {
        @Id Long id;
        @OneToOne @JoinTable(name = "detail_customer", joinColumns = @JoinColumn(name = "detail_id"),
                inverseJoinColumns = @JoinColumn(name = "customer_id")) Customer customer;
    }
    @Entity @Table(name = "\"Order.Detail\"")
    static class QuotedOrder {
        @Id Long id;
        @ManyToOne @JoinColumn(name = "\"Customer.Id\"") Customer customer;
    }
    @Entity @Table(name = "NamedOrders")
    static class NamedOrder {
        @Id Long id;
        @ManyToOne @JoinColumn(name = "customerRef") Customer namedCustomer;
    }
    @Entity @Table(name = "tree_nodes")
    static class TreeNode { @Id Long id; @ManyToOne TreeNode parent; }
    @Entity @Table(name = "mixed_orders") @Access(AccessType.FIELD)
    static class MixedAccessOrder {
        @Id Long id;
        @Transient Customer customer;
        @Access(AccessType.PROPERTY) @ManyToOne @JoinColumn(name = "getter_customer")
        public Customer getCustomer() { throw new AssertionError("Getter must never run"); }
        public void setCustomer(Customer customer) { this.customer = customer; }
    }
    @MappedSuperclass static class Identified { @Id Long id; }
    @Entity @Table(name = "override_parents") @AttributeOverride(name = "id", column = @Column(name = "custom_key"))
    static class OverriddenParent extends Identified {}
    @Entity @Table(name = "override_children")
    static class OverriddenChild { @Id Long id; @ManyToOne @JoinColumn(name = "parent_key") OverriddenParent parent; }
    @Embeddable static class DerivedId implements Serializable { Long customerId; Long sequence; }
    @Entity @Table(name = "derived_orders")
    static class DerivedOrder {
        @EmbeddedId DerivedId id;
        @MapsId("customerId") @ManyToOne @JoinColumn(name = "customer_fk") Customer customer;
    }
    @Entity @Table(name = "derived_children")
    static class DerivedChild {
        @Id Long id;
        @ManyToOne @JoinColumns({@JoinColumn(name = "order_sequence", referencedColumnName = "sequence"),
                @JoinColumn(name = "order_customer", referencedColumnName = "customer_fk")}) DerivedOrder order;
    }
    @Entity static class AmbiguousOrder {
        @Id Long id;
        @Id public Long getOther() { return 0L; }
        @ManyToOne Customer customer;
    }
    @Entity static class ImplicitCompositeChild { @Id Long id; @ManyToOne CompositeParent parent; }
    @Entity static class InvalidInverse { @Id Long id; @OneToOne(mappedBy = "missing") Customer customer; }
}
