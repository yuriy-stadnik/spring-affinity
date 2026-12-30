# Spring Affinity

Spring Affinity is an experimental project for coordinating incoming requests within Spring applications that interact with distributed systems. Its goal is to reduce contention and prevent avoidable failures when requests conflict or run out of order. Requests can involve database operations, publishing to Kafka topics, or calling other services.

The proposed scheduler uses metadata that describes how entities relate, which resources each business operation uses, and which operations depend on others. It combines that metadata with the values in each request so independent work can run concurrently and conflicting or dependent work can wait until it can proceed.

## Project status

The current code builds an immutable dependency graph from metadata collectors. The JPA collector reads foreign-key relationships from owning `@ManyToOne` and `@OneToOne` mappings. The project also includes request metadata extraction, operation descriptors, and graph nodes for tracking work.

Automatic Spring startup discovery, database catalog collection, request-to-descriptor resolution, and transaction dispatch are planned. The [transaction scheduler specification](doc/spring_affinity_specification.md) describes the database use case, with a worked example and implementation roadmap.

## Getting started

Install JDK 21. The project includes the Gradle Wrapper. Start Docker before running the full test suite because the Spring Boot integration test starts PostgreSQL through Testcontainers.

```bash
git clone https://github.com/yuriy-stadnik/spring-affinity.git
cd spring-affinity
./gradlew test
```

To run the metadata collector and static graph tests without Docker, use the following command. On Windows, use `gradlew.bat` in place of `./gradlew`.

```bash
./gradlew test --tests "*JpaAnnotationForeignKeyMetadataCollectorTests" --tests "*StaticDependencyGraphTests"
```

## Build a dependency graph from JPA annotations

Pass your mapped entity classes and a namespace to the collector. This example assumes `Order` and `Customer` are your application's `@Entity` classes and `Order` has a reference to `Customer`. Collection through the class-list constructor works without starting Spring or connecting to a database.

```java
import java.util.List;
import org.syv.springaffinity.dependency.collector.jpa.impl.JpaAnnotationForeignKeyMetadataCollector;
import org.syv.springaffinity.dependency.impl.StaticDependencyGraph;

var collector = new JpaAnnotationForeignKeyMetadataCollector(
        List.of(Customer.class, Order.class), "primary");
var graph = StaticDependencyGraph.collect(List.of(collector));
```

For naming configuration and supported mappings, see the [JPA collector guide](doc/spring_affinity_specification.md#jpa-annotation-collector-usage-and-coverage).
