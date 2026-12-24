package org.syv.springaffinity.dependency.collector.spring.impl;

import jakarta.persistence.*;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.syv.springaffinity.dependency.api.DependencyMetadata;
import org.syv.springaffinity.dependency.api.DependencyMetadataCollector;

import java.util.*;
import java.lang.reflect.Field;

import static org.syv.springaffinity.dependency.api.DependencyMetadata.*;

/**
 * Reads Spring bean-definition class names and Jakarta Persistence relationship annotations
 * without creating the beans. It emits static relation facts; it does not schedule requests.
 */
public final class SpringBeanDefinitionRelationCollector implements DependencyMetadataCollector {
    private final ConfigurableListableBeanFactory beanFactory;
    private final String namespace;

    public SpringBeanDefinitionRelationCollector(ConfigurableListableBeanFactory beanFactory, String namespace) {
        this.beanFactory = Objects.requireNonNull(beanFactory, "beanFactory");
        if (namespace == null || namespace.isBlank()) throw new IllegalArgumentException("namespace must not be blank");
        this.namespace = namespace;
    }

    @Override
    public String sourceId() {
        return "spring-bean-definitions:" + namespace;
    }

    @Override
    public DependencyMetadata collect() {
        Map<String, Class<?>> classesByName = new TreeMap<>();
        for (String beanName : beanFactory.getBeanDefinitionNames()) {
            BeanDefinition definition = beanFactory.getBeanDefinition(beanName);
            String className = definition.getBeanClassName();
            if (className == null) continue;
            try {
                Class<?> beanClass = Class.forName(className, false, beanFactory.getBeanClassLoader());
                if (beanClass.isAnnotationPresent(Entity.class))
                    classesByName.put(beanClass.getName(), beanClass);
            } catch (ClassNotFoundException exception) {
                throw new IllegalStateException("Cannot inspect bean definition " + beanName + " class " + className, exception);
            }
        }
        return collectRelations(classesByName.values());
    }

    private DependencyMetadata collectRelations(Collection<Class<?>> entities) {
        Map<NodeId, Node> nodes = new LinkedHashMap<>();
        Map<EdgeId, Edge> edges = new LinkedHashMap<>();
        Set<Class<?>> known = Set.copyOf(entities);
        for (Class<?> owner : entities) {
            NodeId ownerId = entity(owner);
            nodes.put(ownerId, new Node(ownerId, Map.of()));
            for (Field field : owner.getDeclaredFields()) {
                addRelation(owner, ownerId, field.getName(), field.getType(), field, known, nodes, edges);
            }
            for (java.lang.reflect.Method method : owner.getDeclaredMethods()) {
                if (method.getParameterCount() == 0 && method.getReturnType() != void.class
                        && (method.getName().startsWith("get") || method.getName().startsWith("is"))) {
                    String property = propertyName(method.getName());
                    addRelation(owner, ownerId, property, method.getReturnType(), method, known, nodes, edges);
                }
            }
        }
        return new DependencyMetadata(new ArrayList<>(nodes.values()), new ArrayList<>(edges.values()));
    }

    private void addRelation(Class<?> owner, NodeId ownerId, String property, Class<?> declaredType,
                             java.lang.reflect.AnnotatedElement member, Set<Class<?>> known,
                             Map<NodeId, Node> nodes, Map<EdgeId, Edge> edges) {
        boolean oneToMany = member.isAnnotationPresent(OneToMany.class);
        boolean manyToMany = member.isAnnotationPresent(ManyToMany.class);
        if (!oneToMany && !manyToMany) return;
        OneToMany one = member.getAnnotation(OneToMany.class);
        ManyToMany many = member.getAnnotation(ManyToMany.class);
        if ((one != null && many != null) || (one != null && !one.mappedBy().isEmpty())
                || (many != null && !many.mappedBy().isEmpty())) return;
        Class<?> target = one != null && one.targetEntity() != void.class ? one.targetEntity()
                : many != null && many.targetEntity() != void.class ? many.targetEntity() : collectionElement(declaredType);
        if (!known.contains(target)) return;
        NodeId targetId = entity(target);
        nodes.putIfAbsent(targetId, new Node(targetId, Map.of()));
        EdgeKind kind = manyToMany == true ? EdgeKind.JOIN_TABLE : EdgeKind.ASSOCIATION;
        Edge edge = new Edge(ownerId, targetId, kind, property,
                Map.of("propertyPath", List.of(property), "relation", List.of(manyToMany ? "MANY_TO_MANY" : "ONE_TO_MANY"),
                        "mappedBy", List.of(""), "evidence", List.of("JPA_ANNOTATIONS")));
        Edge existing = edges.putIfAbsent(edge.id(), edge);
        if (existing != null && !existing.equals(edge)) throw new IllegalArgumentException("Conflicting relation " + edge.id());
    }

    private NodeId entity(Class<?> type) {
        return new NodeId(NodeKind.ENTITY, namespace, type.getName());
    }

    private static Class<?> collectionElement(Class<?> type) {
        if (!Collection.class.isAssignableFrom(type)) throw new IllegalArgumentException("Relationship must use a parameterized Collection");
        throw new IllegalArgumentException("Declare targetEntity when collection element type cannot be resolved from bean definition annotations");
    }

    private static String propertyName(String method) {
        int prefix = method.startsWith("is") ? 2 : 3;
        return java.beans.Introspector.decapitalize(method.substring(prefix));
    }
}
