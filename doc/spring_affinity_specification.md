# Spring Affinity | Transaction scheduler specification

**Review draft · Java 21 · Spring Boot 4.1.2 · Spring Data JPA and JDBC**

Spring Affinity would decide which database transactions can run together by combining application metadata, database constraints and the values in each request. A transaction waiting for another transaction would occupy neither a worker nor a JDBC connection.

**Current implementation.** The [metadata model](../src/main/java/org/syv/springaffinity/dependency/api/DependencyMetadata.java), [collector interface](../src/main/java/org/syv/springaffinity/dependency/api/DependencyMetadataCollector.java) and [static graph](../src/main/java/org/syv/springaffinity/dependency/impl/StaticDependencyGraph.java) exist. The [annotation-based JPA foreign-key collector](../src/main/java/org/syv/springaffinity/dependency/collector/jpa/impl/JpaAnnotationForeignKeyMetadataCollector.java) implements that interface and extracts owning `@ManyToOne` and `@OneToOne` dependencies directly from Jakarta Persistence annotations, without Hibernate analysis or database catalog access; see its [usage and coverage](#jpa-annotation-collector-usage-and-coverage). The [request package](#caller-contract) captures an operation ID and entity identities supplied with a request or derived by a known server API, without executing work. An [operation descriptor template](../src/main/java/org/syv/springaffinity/operation/api/OperationDescriptor.java) now holds resolved scheduling inputs. The bean-definition relation collector is a limited prototype. Automatic startup discovery, the enabling annotation, descriptor resolution, dispatch and Spring transaction execution remain proposed.

**For review.** This is the proposed canonical design document. Choices that remain unsettled are marked as proposals. Start with the [worked example](#worked-example), [discovery rules](#3-automatic-dependency-discovery) and [delivery plan](#12-implementation-roadmap).

## Contents

| Design | Execution | Delivery |
| --- | --- | --- |
| [1. Scope](#1-scope) | [6. Runtime resolution](#6-runtime-resolution) | [11. Configuration and monitoring](#11-configuration-and-monitoring) |
| [2. Architecture](#2-architecture) | [7. Scheduling algorithm](#7-scheduling-algorithm) | [12. Implementation roadmap](#12-implementation-roadmap) |
| [3. Automatic dependency discovery](#3-automatic-dependency-discovery) | [8. Resource management](#8-resource-management) | [13. Acceptance tests](#13-acceptance-tests) |
| [4. Dependency catalog](#4-dependency-catalog) | [9. Transaction lifecycle](#9-transaction-lifecycle) | [14. References](#14-references) |
| [5. Static graph](#5-static-graph) | [10. Java and Spring API](#10-java-and-spring-api) | |

## 1. Scope

The first release schedules independent, synchronous database operations in one JVM. Each submission starts outside an active transaction and uses one local transaction manager, known routing and a complete description of its database access. The worker starts a new `REQUIRED` transaction. Internal calls joining that transaction share its outcome.

A **dependency** determines which operation must finish first. A **capacity limit** determines whether a ready operation can start. A database constraint may impose ordering, supply a validation rule or have no scheduling effect. A business rule such as a daily limit enters this model only through a concrete data resource or an explicit prerequisite.

Database constraints, isolation, timeouts and rollback remain necessary. Other application instances, unmanaged writers and undisclosed effects can still cause contention or deadlock. Distributed commit, durable queues and cluster-wide ordering are outside the first release.

### Decisions proposed for review

| Question | Proposed choice | Reason |
| --- | --- | --- |
| What does `submit` return? | [`Submission<T>`](#10-java-and-spring-api) containing the node ID and completion stage | Callers can inspect or cancel a submission and refer to it as a prerequisite. |
| Which configuration names apply? | [`spring.affinity.*`](#11-configuration-and-monitoring) throughout | Use a single namespace for the starter. |
| What if access is unknown? | [Reject by default](#6-runtime-resolution). Allow explicitly bounded conservative coverage. | An implicit bypass would invalidate ordering claims. |
| Can a temporary ID identify a new row? | Use it only to track the request. [Protect known unique values or a broader scope](#6-runtime-resolution). | Another transaction cannot identify the same row by a private request ID. |
| What happens on cancellation? | [Withdraw the work and retain any required ordering barrier](#9-transaction-lifecycle). | Later work must still wait for earlier conflicts. |
| When is a resource free? | [After outcome and cleanup are established](#9-transaction-lifecycle). | The completion callback alone cannot establish connection return. |
| When is discovery delivered? | Add [Phase 0](#12-implementation-roadmap) for discovery and a testable example. | Prove automatic extraction before relying on it in scheduling. |

## 2. Architecture

```text
JPA annotations ──→ JPA metadata ────────┐
    (independent, parallel extraction)  ├→ Select either or combine
JDBC catalog ─────→ Database metadata ──┘             │
                                                     ↓
Spring attributes + operation contracts + configuration
                                 ↓
                       Static graph snapshot
                                 ↓
Operation contract + arguments + routing
                                 ↓
                        Runtime descriptor
                                 ↓
               Conflict index and transaction queues
                                 ↓
                Ready work + worker and pool budgets
                                 ↓
             Worker → transaction → outcome → cleanup
                                 ↓
                 Update queues and notify callers
```

### Worked example

Suppose `Order.customer_id` references `Customer.id`. The schema declares a unique index on `(tenant_id, external_ref)` that the entity omits. The operation contract identifies an order insert and binds the input fields. The proposed resolver combines those facts before calling the database.

| Submission in arrival order | What the scheduler learns | Expected behavior |
| --- | --- | --- |
| A creates customer 7 | A produces parent key 7. | A may start if it has capacity. |
| B inserts order 41 for customer 7 with unique value `(9, X)` | B names A as its creator prerequisite. B writes row 41 and claims `(9, X)`. | Wait for A to commit and finish cleanup. Fail B if A rolls back. |
| C inserts order 42 for existing customer 8 with `(9, X)` | Different row and parent, same database unique value. | Wait for B's ordering requirement to clear. The database can still reject a duplicate. |
| D inserts order 43 for existing customer 8 with `(9, Y)` | D and C both use parent 8. Their row and unique keys differ. | D can run while B and C wait, subject to capacity. |

The example separates three questions. The schema identifies possible constraints. Request values reveal actual overlap. An explicit prerequisite tells the scheduler that B needs A's successful commit. The foreign key alone cannot identify a particular earlier submission.

## 3. Automatic dependency discovery

### At startup

Spring JPA metadata and database metadata are separate, independently selectable inputs. Neither collector consumes the other collector's output. Once its own prerequisites are ready, each may run alone or concurrently with the other. Resolve shared physical namespaces from configuration before combining results; do not make database catalog extraction depend on JPA initialization.

The intended lifecycle performs annotation discovery and builds an annotation-derived graph before ordinary application beans are instantiated. The [startup lifecycle and enabling annotation](#startup-lifecycle-and-enabling-annotation) define that requirement. A later database phase can enrich the graph after its own infrastructure is ready; request admission waits for the selected metadata and execution configuration to be validated.

The current [Spring bean-definition relation collector](../src/main/java/org/syv/springaffinity/dependency/collector/spring/impl/SpringBeanDefinitionRelationCollector.java) is a manually invoked prototype, with no automatic lifecycle registration. It inspects registered bean-definition class names without creating those beans. It considers only directly declared fields/getters on classes annotated `@Entity`, requires explicit `targetEntity` for collection relationships, skips inverse `mappedBy` relationships and targets absent from the discovered set, and emits logical relation edges rather than physical join-table/key definitions. It does not implement inherited/embedded access resolution, complete entity discovery or scheduling. Ordinary JPA entities often have no Spring bean definition, so this prototype cannot establish complete coverage.

| Collector or stage | Source and extraction | Output and validation |
| --- | --- | --- |
| Spring JPA collector | In the intended startup path, discover classes from bean definitions plus configured entity packages/classes before ordinary bean creation. Pass the resulting explicit class list to the annotation reader. The existing metamodel constructor is an optional later discovery path. Inspect annotations on fields/getters and inherited/embedded mappings, using supplied naming rules. Broader collection, version and cascade extraction is proposed. | A standalone annotation-derived snapshot mapping Java properties to columns. Preserve distinct association paths and mark constraints as mapping declarations, not confirmed database enforcement. Hibernate mapping analysis and database metadata collection are not required. |
| Database collector | Read JDBC `DatabaseMetaData` and a vendor catalog adapter using its own connection once the DataSource is ready. Extract tables, columns, primary keys, unique indexes, foreign keys, referenced column order and referential actions. | A standalone database metadata snapshot with physical identities and schema-only constraints. Flag unsupported expressions, partial indexes and comparison rules. No entities or `EntityManagerFactory` are required. |
| Spring operation collector | Read `TransactionAttributeSource` on the invoked method and target class, including composed annotations. Inspect repository contracts, lock modes, modifying queries and explicit declarations. | Operation attributes and templates for binding arguments to resources. Resolve entity bindings against JPA metadata when selected; database-only use requires physical table/column bindings from a supported adapter or declaration. |
| Configuration collector | Identify transaction managers, DataSources, aliases, executors, pool maxima, reserved margins and routing options. | Physical namespaces and validated budgets. A resolved database identity and a connection pool ID serve different purposes. |
| Composition and publication | Select JPA metadata, database metadata or both. Wait for all selected collectors, normalize their completed results and build the [static graph](#5-static-graph). | Publish one validated snapshot for the selected mode. Preserve source provenance and coverage gaps. Check each supported operation for usable bindings and capacity. |

### Startup lifecycle and enabling annotation

The future library is enabled on a Spring application configuration class through a proposed `@EnableSpringAffinity` annotation. Its configuration selects entity packages or explicit entity classes, metadata sources, a resource namespace, naming rules, operation declarations and scheduler settings. This annotation and its startup integration are not implemented yet.

```java
// Proposed application configuration; the enabling annotation does not exist yet.
@Configuration
@EnableSpringAffinity(entityPackages = "com.example.orders", namespace = "primary")
public class AffinityConfiguration {
}
```

The attribute names above are proposed. Source selection, naming and capacity settings use the `spring.affinity.*` configuration namespace. Configuration must have one documented precedence rule and fail on contradictory declarations.

1. **Read configuration and definitions.** After application configuration and bean definitions are registered, run the proposed discovery infrastructure before ordinary application beans are instantiated. Read class and factory-method type metadata without invoking factories, constructors, getters or `getBean()` to discover application types. Infrastructure needed for discovery is distinct from the application beans being inspected.
2. **Find all configured entities.** Combine entity classes identified by bean definitions with an annotation scan of explicitly configured entity packages and explicit class entries. Include entities that are not Spring beans. Load classes without initialization where reflection is required; entity instances are never created for collection. Resolve inherited/embedded mappings and relationship targets, and report missing types or unsupported definitions rather than accepting incomplete coverage.
3. **Build the early graph.** Use the explicit-class-list constructor of the annotation collector, normalize identities with supplied naming configuration and validate all endpoints. Publish the immutable annotation-derived graph before ordinary application bean instantiation. This step must not require `EntityManagerFactory`, a DataSource instance or a database catalog connection. Static graph cycles are allowed; they are not request execution cycles.
4. **Initialize execution infrastructure.** Allow normal bean creation, resolve actual managers, routes, executors and pools, and collect database metadata when selected. Database extraction may overlap other independent collection once its own DataSource is ready; it need not wait for JPA initialization. Combined mode publishes a final validated snapshot only after all selected sources succeed. The early annotation graph remains a distinct artifact while that enrichment is pending.
5. **Enable request admission.** Activate scheduling only after the final selected snapshot, operation bindings, routing and capacity are validated. Each request pins that snapshot version and supplies runtime values before queue registration. Startup failure must prevent admission; no partial graph can silently enable request execution.

For database-only mode, the early annotation phase is disabled and the graph is built when database infrastructure is ready. For JPA-only mode, the early graph supplies the static mapping input, while execution still waits for transaction and capacity validation. The existing `EntityManagerFactory` constructor requires an already created factory and therefore cannot fulfill the early discovery requirement. A manual call with explicit classes can build the graph early today; automatic integration through the enabling annotation remains future work.

### Common static collector interface

Every static metadata collector must implement the existing `DependencyMetadataCollector` interface. Use this single provider-neutral contract for JPA, database, Spring operation, explicit declaration, configuration and static policy sources. Each implementation supplies the same `DependencyMetadata` model; source-specific APIs remain inside the adapter.

The interface and shared metadata records live in `org.syv.springaffinity.dependency.api`.
The graph builder lives in `org.syv.springaffinity.dependency.impl`. Concrete JPA and Spring collectors live in `dependency.collector.jpa.impl` and `dependency.collector.spring.impl`. The API package does not depend on implementation classes or provider libraries.

```java
public interface DependencyMetadataCollector {
    String sourceId();

    DependencyMetadata collect();
}
```

| Contract | Requirement |
| --- | --- |
| Source identity | `sourceId()` returns a stable, nonblank identifier unique within a collection run, such as `jpa:primary` or `jdbc:primary`. It identifies the source, not a request or collection attempt. |
| Inputs | Inject the source handle and immutable collection configuration into the implementation. JPA and database collectors must not require each other's output. Resolve shared namespace conventions before collection. |
| Result | `collect()` returns a non-null, immutable `DependencyMetadata` snapshot of static nodes, edges and attributes. Include endpoints required for independent use. An empty snapshot means successful collection with no applicable facts, not a collection failure. |
| Coverage | Emit only supported, established facts. Preserve unknown or unsupported facts in the proposed discovery report; do not treat missing facts as proof of absence. The current return type contains nodes and edges only, so report coverage separately until a reporting API is defined. |
| Failure and ownership | Propagate collection errors; never return partial success after a failed extraction. Close connections and other resources acquired by the call. Do not close injected, application-owned DataSources or entity manager factories. |
| Concurrency | Different collector instances may run concurrently using isolated results and resources. The interface does not imply that an instance is thread-safe: orchestration must serialize calls to the same instance unless it explicitly supports concurrent calls. |
| Refresh and publication | A call produces a fresh snapshot and does not mutate a published graph. Orchestration selects collectors, waits for completion, normalizes identities, validates and publishes atomically. Scheduling and graph merging are outside the collector. |

The following implementation names are proposed; the common interface and metadata model already exist.

`JpaAnnotationForeignKeyMetadataCollector` now implements the to-one foreign-key subset of the proposed JPA collector. It does not yet supply the full mappings, cascades and version coverage listed below.

| Proposed implementation | Extraction responsibility | Example source ID |
| --- | --- | --- |
| `JpaMetadataCollector` | JPA annotation mappings, identities, associations, ORM cascades and versions | `jpa:primary` |
| `DatabaseMetadataCollector` | JDBC and vendor catalogs, physical keys, constraints and referential actions | `jdbc:primary` |
| `SpringOperationMetadataCollector` | Repository/query templates and effective Spring transaction attributes | `spring:operations` |
| `DeclaredAccessMetadataCollector` | Explicit static access declarations and binding templates | `declared:access` |
| `ConfigurationMetadataCollector` | Registered managers, routes, executors, pool settings and deployment budgets | `configuration:application` |
| `SchedulerPolicyMetadataCollector` | Static conflict, admission and timeout policies | `policy:scheduler` |

Derived requirements that combine sources are computed after collection. Runtime measurements and transaction outcomes are handled separately from these static implementations.

### JPA annotation collector usage and coverage

`JpaAnnotationForeignKeyMetadataCollector` is implemented in `dependency.impl` and implements the common interface in `dependency.api`. Its source ID is `jpa:` followed by the namespace. Use an explicit class list for collection before JPA initialization:

```java
import java.util.List;
import org.syv.springaffinity.dependency.api.DependencyMetadata;
import org.syv.springaffinity.dependency.api.DependencyMetadataCollector;
import org.syv.springaffinity.dependency.collector.jpa.impl.JpaAnnotationForeignKeyMetadataCollector;
import org.syv.springaffinity.dependency.impl.StaticDependencyGraph;

// Customer and Order are application @Entity classes; no entity instances are needed.
DependencyMetadataCollector collector = new JpaAnnotationForeignKeyMetadataCollector(
        List.of(Customer.class, Order.class), "primary");
DependencyMetadata metadata = collector.collect();
StaticDependencyGraph graph = StaticDependencyGraph.collect(List.of(collector));
```

The two collection calls above demonstrate separate entry points; callers needing only a graph use the graph call alone. Each call creates isolated accumulation state and returns immutable metadata. It opens no sessions or JDBC connections and does not inspect Hibernate mapping APIs.

An optional constructor accepts an initialized `EntityManagerFactory` and namespace. It checks `isOpen()` and reads `getMetamodel().getEntities()` to capture the classes, then uses the same annotation reader. It does not unwrap or close the factory. This is a later discovery convenience, not the intended pre-instantiation integration.

**Naming configuration.** The two-argument constructors preserve annotation/default logical names and use empty default catalog/schema. They do not infer Spring Boot or provider naming configuration. The class-list constructor also accepts explicit default catalog, default schema and `UnaryOperator<String> physicalNames`:

```java
import java.util.function.UnaryOperator;

// Identity is correct only when application physical identifiers match logical names.
UnaryOperator<String> physicalNames = UnaryOperator.identity();
DependencyMetadataCollector configuredCollector = new JpaAnnotationForeignKeyMetadataCollector(
        List.of(Customer.class, Order.class), "primary", "", "public", physicalNames);
```

Supply the application's naming rule when identifiers differ. It must be deterministic and safe for the intended collection concurrency. It transforms unquoted identifiers, including explicit names; double-quoted identifiers preserve exact spelling. A null or blank naming result fails collection. Resolve DataSource aliases to the same physical namespace before combining collectors.

| Annotation or mapping | Current annotation-reader behavior |
| --- | --- |
| `@Entity`, `@Table`, `@Column` | Reads entity/table names, qualified catalog/schema and relevant column declarations; all classes supplied as entities must have `@Entity`. |
| `@ManyToOne`, owning `@OneToOne`, `targetEntity` | Creates owning reference dependencies. The target must be in the supplied entity set. |
| `mappedBy` on `@OneToOne` | Validates the owning property and target, then avoids emitting a reversed FK. |
| `@JoinColumn`, `@JoinColumns` | Reads explicit joins and supported single-key defaults. Composite joins preserve column/reference pairing and require explicit references when defaults cannot resolve them portably. |
| `@Id`, `@EmbeddedId`, `@IdClass`, `@MapsId` | Resolves simple, composite and derived identifiers from annotated entity members, including partial `@MapsId` bindings. |
| `@PrimaryKeyJoinColumn`, `@PrimaryKeyJoinColumns` | Resolves supported shared-primary-key `@OneToOne` joins; incompatible key sizes fail. |
| `@MappedSuperclass`, `@Embedded`, `@Embeddable` | Traverses inherited and embedded mapping members and property paths. |
| `@Access`, `@Transient` | Selects fields/getters according to access rules and excludes transient members. Ambiguous default access fails. Getters are inspected, never executed. |
| `@AttributeOverride(s)`, `@AssociationOverride(s)` | Applies column and relationship overrides on supported inherited/embedded paths. |
| `@Inheritance` | Supports `SINGLE_TABLE`; joined and table-per-class strategies require a separate mapping adapter and currently fail where encountered. |
| To-one `@JoinTable`, `@SecondaryTable(s)` | Includes physical reference and supplemental owner-key dependencies. This does not implement collection association discovery. |
| `@ForeignKey` | Retains the declared generation mode without claiming deployed database enforcement. |

Each dependency emits a `FOREIGN_KEY` node with paired `columns` and `referencedColumns`, a `KEY_OF` edge to the referencing table, and a `REFERENCES` edge to the parent `PRIMARY_KEY` or declared alternate `UNIQUE_KEY`. Supporting entity, table, key and association facts make the source snapshot structurally self-contained. Alternate-key declarations remain mapping evidence, not proof of deployed uniqueness.

**Synthetic identities and evidence.** Mapping keys use synthetic names rather than database constraint names. Relationship paths distinguish separate references to the same target. The synthetic path suffix `.$owner` identifies the supplemental table's owner-key leg and must not be treated as a Java property binding. A future schema merge reconciles equivalent keys using physical tables and paired columns and retains original names as provenance.

`evidence=JPA_ANNOTATIONS` marks the source. `constraintMode` preserves `CONSTRAINT`, `NO_CONSTRAINT` or `PROVIDER_DEFAULT`. For an explicit mode, `constraintDeclared` is `true` or `false`; for `PROVIDER_DEFAULT`, it is omitted because enforcement is unknown. `NO_CONSTRAINT` controls generation intent and does not erase the application relationship dependency.

**Coverage boundary.** This collector does not supply collection associations, ORM cascade operations, database-only constraints, complete service-method access sets or runtime values. XML mappings and provider extensions, including formula joins, are outside its contract and must not be passed to it as authoritative mappings. Missing targets, invalid `mappedBy`, ambiguous access, unresolved composite joins and unsupported inheritance produce errors rather than a partially returned snapshot. Provider-specific effects require an explicit adapter or declaration before scheduling can claim complete access coverage.

Collector and graph verification commands:

```bash
./gradlew test --tests '*JpaAnnotationForeignKeyMetadataCollectorTests' --tests '*StaticDependencyGraphTests'
```

The existing annotation-reader tests use annotated classes and a standard JPA interface test double, without initializing Spring, Hibernate or a database. They do not establish that the future startup lifecycle or bean-definition prototype is complete.

### Dynamic collector compatibility

The static interface cannot be reused unchanged for request-specific dynamic metadata. Its no-argument method returns static graph facts, while dynamic resolution needs an operation, request values, resolved routing and a pinned static snapshot. Putting request IDs, actual resource values, pool measurements or transaction outcomes into `DependencyMetadata` would violate that model's contract.

Use a separate, proposed contract for collectors that resolve request access before admission:

```java
public interface DynamicDependencyMetadataCollector {
    String sourceId();

    ResolvedAccess collect(OperationResolutionContext context);
}
```

`OperationResolutionContext` is a proposed immutable input containing the operation template, captured argument values, resolved routing and pinned static snapshot/version. `ResolvedAccess` is a proposed immutable result containing concrete resource scopes, access and lock modes, bound keys, required prior values and explicit coverage gaps. These types and the dynamic interface are not implemented. Static collectors emit binding templates; dynamic collectors apply them to a submission. A coordinating resolver combines the results, rejects unresolved coverage and builds the `OperationDescriptor` before registration.

Dynamic collectors must isolate per-submission state and must not discover additional effects after admission. Collectors can run in parallel only when their inputs are ready and their work is independent. Transaction completion events and changing pool/executor observations need lifecycle listeners or timestamped observation snapshots; they do not belong in either the static graph or an already admitted request's access result.

A generic `MetadataCollector<C, M>` with `sourceId()` and `M collect(C context)` could share orchestration code between static and dynamic collection later. It would still require separate typed input/output contracts and would change the existing static API. Keep the existing static interface and the proposed dynamic interface separate for now; share identity, error handling and orchestration utilities where useful.

### Independent and combined use

| Selected metadata | Available facts | Coverage required before scheduling |
| --- | --- | --- |
| Spring JPA only | Entity-to-table mappings, mapped identities and associations, ORM cascades, versions and declared constraints | Database-only constraints and effects remain unknown. Supply missing facts through explicit declarations or use a proven conservative scope; reject operations whose complete access cannot be established. |
| Database only | Physical tables, columns, keys, constraints and supported database effects | No Java property mappings, ORM cascades or repository semantics are inferred. Bind operations directly to physical resources through supported adapters or explicit declarations. |
| Both | Union of JPA mapping facts and database facts, extracted independently and optionally in parallel | Match physical identities and key column order, retain facts unique to either source and validate overlaps before publishing. Preserve declared mappings separately from observed enforcement; reject unresolved contradictions. |

Each metadata snapshot must include the endpoints needed to use it independently. Standalone extraction and inspection do not require a scheduling operation. In every mode, scheduling still requires operation bindings, transaction configuration and complete access coverage. A disabled collector is not a failed collector: failure of a selected collector prevents publication of that candidate snapshot, with no silent downgrade to another mode. Previously published snapshots remain subject to the refresh rules below.

Parallelism applies to extraction, not concurrent mutation of the graph. The proposed orchestration layer collects into isolated results, then normalizes and merges them deterministically after the selected tasks complete. Collector completion order must not change the result. Independent extraction does not guarantee a common instant across changing mappings and schemas; record source versions where available and validate compatibility on publication.

### At submission

Follow the [descriptor construction chain](#descriptor-construction-chain) to identify the operation and affected entity instances, bind them to the selected static snapshot, resolve request-specific access and routing, and produce the validated descriptor. Only then may the coordinator compare it with earlier requests.

**Limits of inference.** A relationship describes possible access. A service method can conditionally skip it, modify other entities during flush or call a procedure. Discovery during SQL execution is too late to protect that submission. Require a declaration, a resolver with a known coverage boundary or a conservative scope covering every possible effect. Otherwise reject it.

**Proposed discovery report.** For each operation, report the mapped resource, evidence source, binding, unresolved facts and decision. Distinguish inferred, declared, widened and rejected access. Preserve source IDs for review and omit raw customer values from diagnostics. This report would make automatic discovery independently testable.

**Versioning.** A JPA `@Version` value belongs to a row. A snapshot version identifies the metadata used for a submission. A schema history or registry adapter would be a separate extension. On refresh, keep resource identities compatible with active work or drain before switching. Keep capacity limits fixed during the first release and alert on configuration drift.

## 4. Dependency catalog

The 57 dependency IDs from the [original dependency table](#4-dependency-catalog) are retained and grouped below by **where facts must be extracted**. An ID appears in more than one table when independent sources supply different evidence for the same dependency. This does not require both sources to be enabled. Combine their evidence only in combined mode; preserve unknown facts and validate coverage in either standalone mode.

**Priority** follows the [21 feature groups](#12-implementation-roadmap). P0 covers the first supported path, P1 expands supported operations and P2 improves concurrency or coordination. Row-level assignments refine the original groups for review. Reject or safely cover any unsupported effect, regardless of priority.

[JPA mappings](#spring-jpa-metadata) · [Database catalogs](#database-metadata) · [Operations](#operation-and-query-metadata) · [Spring transactions](#spring-transaction-metadata) · [Configuration](#configuration-and-deployment-metadata) · [Derived policies](#scheduler-policy-and-derived-requirements) · [Runtime observations](#runtime-observation-sources)

### Spring JPA metadata

Discover managed Java classes through the standard JPA metamodel or an explicit class list, then extract facts from Jakarta Persistence annotations. These describe application intent and ORM behavior; they do not prove which constraints are deployed. Provider-specific naming needs explicit configuration; XML and provider-specific mappings are outside the annotation collector's contract.

| ID | Dependency or restriction and extraction source | Static representation | Runtime value and scheduling action | Priority |
| --- | --- | --- | --- | --- |
| 01 | Entity mapping · `@Entity`, `@Table`, provider | `ENTITY → MAPS_TO → TABLE` | Resolve the database, catalog, schema and table for the requested entity. | P0 |
| 02 | Secondary tables · `@SecondaryTable`, `@SecondaryTables` | `SECONDARY_TABLE` | Include each physical table actually read or written for the ID. | P0 |
| 03 | Shared table · `@Inheritance`, `@DiscriminatorColumn` | `INHERITS_FROM`, `MAPS_TO` | Resolve concrete type and ID. Different Java types can share a row. | P0 |
| 04 | Primary key · `@Id`, JPA metamodel | `PRIMARY_KEY`, `KEY_OF` | Bind the ID to the physical row. | P0 |
| 05 | Composite key · `@EmbeddedId`, `@IdClass` | Ordered key columns | Use every component in normalized mapping order for equality and hashing; reconcile database key order when that source is selected. | P0 |
| 06 | Derived identity · `@MapsId`, ID association | `DERIVED_IDENTITY` | Resolve the parent ID and remaining dependent components. | P0 |
| 07 | Alternate identity · `@Column(unique=true)`, `@Table` | `UNIQUE_KEY` | Bind all candidate columns, as declared in the mapping. | P0 |
| 08 | Owning to-one · `@ManyToOne`, `@OneToOne`, `@JoinColumn`, `@JoinColumns` | `ASSOCIATION`, declared `FOREIGN_KEY`, `REFERENCES` | Bind child and referenced parent values. Reassignment covers old and new keys. | P0 |
| 09 | Inverse collection · `mappedBy` | Inverse `ASSOCIATION` | Follow the owning side and include only affected children when known. | P1 |
| 10 | Join rows · `@ManyToMany`, `@JoinTable`, `@ElementCollection` | `JOIN_TABLE`, keys and references | Protect the join-row key and endpoint references. Independent join rows may overlap. | P1 |
| 11 | Persist, merge or remove · ORM cascade metadata | `CASCADE` and operations | Expand to affected entities reached by this operation. | P1 |
| 12 | Orphan removal · `orphanRemoval=true` | `ORPHAN_REMOVAL` | Include removed child IDs as deletes. Missing prior state requires wider coverage or rejection. | P1 |
| 15 | Declared nullability and checks · `nullable`, `@Check` | `CONSTRAINT → CONSTRAINS → TABLE` | Validate proposed values only where understood. A local check alone creates no ordering edge. | P0 |
| 16 | Generated ID · `@GeneratedValue`, provider | Key generation strategy | Protect known unique or table scope until a real ID exists. Resolve dependent submissions only with usable keys. | P1 |
| 24 | Optimistic version · `@Version` | Version property and column | Compare expected version during execution. A stale write may fail. Retry needs a policy. | P0 |

### Database metadata

Extract directly from JDBC metadata and vendor catalogs, independently of JPA. Include physical table and column nodes even when no entity maps them. Record database referential actions separately from ORM cascades; flag hidden or unsupported effects for declarations or rejection.

| ID | Dependency or restriction and extraction source | Static representation | Runtime value and scheduling action | Priority |
| --- | --- | --- | --- | --- |
| 04 | Primary key · JDBC primary-key metadata | `PRIMARY_KEY`, `KEY_OF` | Bind physical key columns without requiring a Java entity. | P0 |
| 05 | Composite key · JDBC key sequence | Ordered key columns | Bind every component in database key order. | P0 |
| 07 | Alternate identity · JDBC unique indexes and vendor catalogs | `UNIQUE_KEY` | Bind candidate columns, including schema-only keys. | P0 |
| 08 | Physical reference · JDBC foreign keys and vendor catalogs | `FOREIGN_KEY`, `REFERENCES` | Bind child and parent columns without inferring a Java association. Include old and new keys on reassignment. | P0 |
| 10 | Join-row constraints · database table, key and FK metadata | `TABLE`, keys and references | Protect physical join rows through operation bindings; do not infer ORM collection ownership from the schema. | P1 |
| 13 | FK existence · JDBC foreign keys and vendor catalogs | `FOREIGN_KEY → REFERENCES` parent key | Coordinate parent creation, use, cleanup and invalidation using the [reference rules](#foreign-key-rules). | P0 |
| 14 | Unique enforcement · JDBC unique indexes and vendor constraint catalogs | `UNIQUE_KEY`, comparison rules | Serialize competing writes across different primary keys. Include old and new values on change. | P0 |
| 15 | Enforced nullability and checks · JDBC columns and vendor check catalogs | `CONSTRAINT → CONSTRAINS → TABLE` | Validate only understood rules. A local check alone creates no ordering edge. | P0 |
| 16 | Generated columns · JDBC column metadata and vendor identity/sequence catalogs | Database generation facts | Protect a known unique key or wider scope until an ID exists. Do not infer the ORM allocation strategy. | P1 |

### Operation and query metadata

Extract from Spring Data repository contracts, query definitions, supported access adapters and explicit operation declarations. Bind the results to whichever metadata sources are selected; neither schema nor entity relationships alone establish actual operation access.

| ID | Dependency or restriction and extraction source | Static representation | Runtime value and scheduling action | Priority |
| --- | --- | --- | --- | --- |
| 17 | Row read · repository lookup, `EntityManager.find`, declaration | `DECLARED_ACCESS` with `READ` | Bind the row. Apply the configured read policy. | P0 |
| 18 | Row write · save, delete, declared flush effects | `DECLARED_ACCESS` with `WRITE` | Order overlapping writes. Dirty tracking alone may arrive too late. | P0 |
| 20 | Insert against a unique key · operation and constraint | Operation binding to `UNIQUE_KEY` | Add a conflict on the candidate value even when the new row ID is unknown. | P0 |
| 21 | Predicate · derived query, `@Query`, Criteria, declaration | Range scope and predicate | Bind bounds. Widen unproven overlap to table scope when safe. Add precise comparisons later. | P1 / P2 |
| 22 | Bulk update/delete · `@Modifying`, JPQL, JDBC | Table or range write | Cover all affected tables. Narrow only when the adapter proves coverage. | P1 |
| 23 | Native SQL or procedure · `JdbcTemplate`, `SimpleJdbcCall`, native query | Declared effects | Require all affected scopes, including hidden writes. Reject unresolved effects. | P1 |
| 25 | Pessimistic lock · `@Lock`, `LockModeType`, query or entity lock | `lockMode` | Treat the declared lock scope as exclusive. Cover wider effects where necessary. | P0 |
| 28 | Atomic multi-row work · operation contract | All access bindings | Register one node across all queues and release its resources together. | P0 |

### Spring transaction metadata

Extract effective Spring transaction attributes and manager capabilities. Where driver capabilities or DataSource defaults are needed, obtain them from the selected manager/connection independently of JPA mapping extraction.

| ID | Dependency or restriction and extraction source | Static representation | Runtime value and scheduling action | Priority |
| --- | --- | --- | --- | --- |
| 27 | Boundary · `@Transactional`, transaction template, Spring attributes | `OPERATION → USES_TRANSACTION_MANAGER` | Identify one physical transaction. Check proxy interception and caller context. | P0 |
| 29 | `REQUIRED` · Spring propagation | Transaction attribute | Start on the worker. Joined internal calls share its outcome and full declared access. | P0 |
| 30 | `REQUIRES_NEW` · Spring propagation | Independent scope and peak demand | Outer resources may remain held. Budget the additional connection before admission or reject. | P1 |
| 31 | `NESTED` · manager and driver capabilities | Savepoint scope | A savepoint cannot release successors independently. | P1 |
| 32 | `SUPPORTS` · Spring propagation | Conditional participation | Account for joined or nontransactional execution according to context. | P1 |
| 33 | `NOT_SUPPORTED` · Spring propagation | Suspension | Include resources held during suspension and any additional nontransactional access. | P1 |
| 34 | `MANDATORY` · Spring propagation | Existing transaction required | Reject an independent submission without a compatible active transaction. | P1 |
| 35 | `NEVER` · Spring propagation | Transaction forbidden | Reject an active transaction. Standalone nontransactional work needs a separate adapter. | P1 |
| 36 | Isolation · transaction definition, DataSource defaults | `isolation` | Apply the declared policy to reads, predicates and locks. Isolation cannot reveal touched rows. | P0 |
| 37 | Read-only hint · Spring attributes | `readOnly` | Flag or reject conflicting write declarations according to policy. | P0 |
| 38 | Timeout · transaction definition | `transactionTimeout` | Bound execution separately from scheduler waiting. | P0 |
| 41 | Rollback rules · Spring attributes | `rollbackFor`, `noRollbackFor` | Apply exception rules and observe rollback-only status and physical completion. | P0 |

### Configuration and deployment metadata

Extract from registered Spring resources, executor and pool configuration, library settings and server/deployment limits. These are capacity and routing inputs, not inferred data dependencies.

| ID | Dependency or restriction and extraction source | Static representation | Runtime value and scheduling action | Priority |
| --- | --- | --- | --- | --- |
| 42 | Routing · manager qualifier, routing DataSource, configuration | `ROUTES_TO`, `USES_POOL` | Resolve actual manager and pools before admission. Merge aliases for the same physical data. | P0 |
| 43 | Core workers · executor configuration | `EXECUTOR.coreThreads` | Use steady concurrency as a sizing input. | P0 |
| 44 | Maximum workers · executor configuration | `maxThreads` | Bound dispatched and running work with worker permits. | P0 |
| 45 | Work queue · executor or blocking queue | `queueCapacity` | Use direct handoff and bound waiting separately in the scheduler. | P0 |
| 46 | Rejection · executor handler | `rejectionPolicy` | Undo reservations exactly once. Prevent silent discard and caller execution. | P0 |
| 48 | Pool maximum · HikariCP or equivalent | `CONNECTION_POOL.maximumPoolSize` | Bound concurrent demand per pool, including shared executors. | P0 |
| 49 | Reserve · library configuration | `reservedConnections` | Leave room for health checks, administration and unmanaged users. | P0 |
| 50 | Minimum idle · HikariCP configuration | `minimumIdle` | Observe warm capacity separately from the admission ceiling. | P2 |
| 52 | Acquisition timeout · pool configuration | `acquisitionTimeout` | Bound unexpected waits and report a capacity mismatch. | P0 |
| 54 | Multiple DataSources · routing configuration | One demand per pool | Reserve all required budgets atomically. Validate transaction support independently. | P0 |
| 55 | Database-wide budget · server and deployment limits | `SCHEDULER`, `LIMITED_BY` | Allocate a per-instance budget after system reserves. Shared enforcement requires coordination. | P0 / P2 |
| 56 | Pending transactions · library configuration | `maxPendingTransactions` | Reject excess work before creating unbounded queue memberships. | P0 |
| 57 | Dependency wait · library configuration | `dependencyWaitTimeout` | Expire waiting work safely without starting a transaction. | P0 |

### Scheduler policy and derived requirements

Read scheduler policies and derive requirements from validated operation, transaction and routing inputs. These are not facts obtainable from JPA or database catalogs alone.

| ID | Dependency or restriction and extraction source | Static representation | Runtime value and scheduling action | Priority |
| --- | --- | --- | --- | --- |
| 19 | Read/write overlap · consistency policy | `orderedRead`, conflict policy | Compare normalized scopes. Protect ordered reads and exclusive locks. | P0 |
| 26 | Multi-resource ordering · scheduler policy | Canonical key ordering | Register the whole set in one coordinator decision. Use stable ordering for reservations. | P0 |
| 53 | Physical connection demand · derived from propagation, routing and declared access | `USES_POOL.peakConnectionDemand` | Reserve the peak simultaneous demand for each pool. | P0 |

### Runtime observation sources

Observe transaction completion callbacks and executor/pool telemetry during execution. Only identity and policy belong in the immutable graph; changing outcomes and measurements remain runtime state.

| ID | Dependency or restriction and extraction source | Static representation | Runtime value and scheduling action | Priority |
| --- | --- | --- | --- | --- |
| 39 | Commit · transaction synchronization | Outcome policy | Only confirmed commit and cleanup satisfy a success prerequisite. | P0 |
| 40 | Failure · physical completion status | Failure policy | Propagate failure to success-dependent work. Preserve ordering and quarantine uncertainty. | P0 |
| 47 | Active workers · executor metrics | `USES_EXECUTOR` identifies target | Compare active count, pool size and queue size with reservations. | P2 |
| 51 | Pool state · MXBean or Micrometer | Pool identity | Compare active, idle, total and pending counts with the ledger. | P2 |

## 5. Static graph

The implemented graph is an immutable, directed multigraph. A collector supplies a unique nonblank `sourceId()` and a `DependencyMetadata` snapshot from `collect()`. Each collector owns its resources and must propagate collection failures. The graph can contain cycles and self-references. Its edges carry facts about the application.

### Identity and merging

- Use a registered namespace and qualified Java name for entities. Use a full method signature, including declaring class and parameter types, for operations. Name configured resources by their registered keys.
- Build physical identities with `NodeId.table(dataSource, catalog, schema, table)` and `NodeId.key(kind, table, name)`. Resolve aliases and defaults consistently. Preserve identifier case and use empty strings for absent catalog or schema.
- An edge is identified by endpoints, kind and a nonblank qualifier. Use a constraint name or property path so billing and shipping relationships remain distinct.
- Attributes are case-sensitive maps of ordered string lists. Encode scalars as one-element lists, numbers as decimal strings, durations in ISO-8601 and enums in uppercase. Sort unordered sets. Preserve key and referenced-column order. Omit unknown facts.
- Merge identical facts and complementary attributes. Reject contradictions on the same attribute, duplicate sources and unresolved endpoints. Resolve deliberate precedence in the adapter. A later collector may supply a missing endpoint before final validation in combined mode. Each independently usable source snapshot must also include its own required endpoints. Normalize equivalent physical keys before merging, including when ORM and database constraint names differ; retain source names as evidence.
- `nodeSources` and `edgeSources` identify contributing collectors. `incoming` and `outgoing` expose relationships. Attribute-level evidence for a discovery report would need additional tracking.

The graph validates structure and consistency. Adapters must validate SQL meaning, bindings, types, capacity arithmetic and required attributes.

### Adapter conventions

These field names are suggested conventions for the [catalog](#4-dependency-catalog). They describe data an adapter supplies.

| Catalog entries | Recommended attributes |
| --- | --- |
| 01–06, 16 | `javaType`, `inheritance`, `discriminatorColumn`, `columns`, `javaProperties`, `generated`, `generationStrategy` |
| 07–15 | `columns`, `referencedColumns`, `nullSemantics`, `collation`, `onDelete`, `onUpdate`, `mappedBy`, `owningProperty`, `joinColumns`, `ownerColumns`, `inverseColumns`, `operations`, `propertyPath`, `constraintType`, `expression` |
| 17–26 | `accessMode`, `scope`, `keyBindings`, `predicate`, `lockMode`, `orderedRead`, `unknownAccessPolicy`, `versionProperty`, `versionColumn` |
| 27–42 | `propagation`, `isolation`, `readOnly`, `transactionTimeout`, `rollbackFor`, `noRollbackFor`, `routingBinding` |
| 43–57 | Executor settings including `keepAlive`, pool settings including `admissionLimit`, `peakConnectionDemand`, `databaseConnectionBudget`, `multiInstanceMode`, `readWriteConflictPolicy` and queue limits |

### Example using the implemented model

With `DependencyMetadata.*` imported, a schema collector can describe a composite key as follows. A separate ORM collector can refer to the same table ID.

```java
NodeId table = NodeId.table("primary", "", "public", "account");
NodeId pk = NodeId.key(NodeKind.PRIMARY_KEY, table, "account_pk");
DependencyMetadata metadata = new DependencyMetadata(
    List.of(new Node(table, Map.of()),
            new Node(pk, Map.of("columns", List.of("tenant_id", "account_id")))),
    List.of(new Edge(pk, table, EdgeKind.KEY_OF, "account_pk", Map.of())));
```

Use `StaticDependencyGraph.collect(List.of(orm))` for JPA-only metadata, `StaticDependencyGraph.collect(List.of(schema))` for database-only metadata, or `StaticDependencyGraph.collect(List.of(orm, schema))` for combined metadata. The current method invokes collectors sequentially. Parallel extraction is proposed: an orchestration layer runs independent collectors concurrently, waits for the selected results, normalizes identities and wraps completed snapshots as collectors before invoking the existing merge. The resolver supplies actual tenant and account values later.

## 6. Runtime resolution

`OperationDescriptor` contains an `OperationId`, an immutable set of resolved resource accesses and an immutable map of explicit prerequisites from submission IDs to required outcomes. Request entity identities remain in `RequestMetadata`. Transaction execution, metadata versioning, idempotency, capacity and deadlines are future design. The [runtime graph](#operation-nodes) supports predecessor and successor links. Automatic descriptor resolution, edge evaluation and scheduler integration remain proposed.

When transaction execution is implemented, a single configured Spring transaction manager can supply the execution path. Resolve effective transaction attributes in the Spring adapter when an operation needs them. Add routing or transaction attributes to the descriptor only when the scheduler needs those values for a decision before execution.

`OperationDescriptor` does not hold a reference to the complete static `DependencyMetadata`. The future resolver owns lookup against a pinned immutable snapshot and binds request identities to resolved scheduling inputs. Runtime predecessor and successor references belong to operation nodes. Snapshot retention or versioning can be introduced when refresh is implemented.

### Descriptor construction chain

The requester need not know the dependency graph. In the first version, metadata is either included directly in the internal request type or built by a predefined server API from its typed request body. Both paths produce the same `RequestMetadata` before resolution; external clients using that server API need only send the API request body. A future parser may add further request types behind the extraction interface. An operation adapter or application `AccessResolver` constructs one descriptor for the whole request:

```text
request body + deferred work + request metadata (direct or server-derived)
    → identify operation and affected entity types/instances
    → bind identities to the pinned static metadata snapshot
    → resolve actual access and request-specific dependencies
    → resolve transaction, physical routing and capacity
    → validate complete coverage and build OperationDescriptor
    → register with scheduler; discover conflicts with earlier submissions
```

1. **Identify the operation and entities.** Read the `OperationId` and each affected entity type, role and instance ID from `RequestMetadata`. For direct requests these are supplied with the request. For a predefined server API, its implementation maps known body fields to entity identities and supplies its registered operation ID before creating the scheduling request. Reject missing operation or identities. The operation registry may associate the ID with a Java `Method` internally when annotation inspection is needed; the client does not construct a reflection object. Generated IDs need a separately specified identity strategy and are outside the current request API.
2. **Bind to static facts.** Pin one published `DependencyMetadata` snapshot. Match each identified entity type to its mapped table and key nodes, or bind directly to physical tables and keys in database-only mode. Follow relevant foreign keys, unique keys, secondary/join tables and supported effects. Static facts describe possible relationships and constraints; they do not determine which objects this request reads or changes.
3. **Resolve dynamic access.** Use the operation's semantics and actual request values to choose reads, writes, reference uses/invalidations, lock modes, ranges and old/new key values. Expand cascades and other effects only when the selected metadata and adapter establish them. Bind explicit predecessor submission IDs and required outcomes when the request depends on a particular earlier result. These are request-specific facts, produced by the proposed dynamic collectors or `AccessResolver`, not stored in `DependencyMetadata`.
4. **Resolve execution context.** Determine the effective Spring transaction attributes, manager, physical DataSource aliases and pool/executor demand. Normalize every resource to a physical identity after routing. Compute queue and execution deadlines and peak simultaneous connections by pool.
5. **Validate and build.** Deduplicate resources, check that all possible effects are covered, and reject unresolved IDs, prior values, routing or capacity requirements unless a proven conservative scope covers them. Freeze the template ID, snapshot version, resolved accesses, explicit prerequisites and execution settings into an immutable `OperationDescriptor`. No new access may appear after admission.
6. **Register.** The scheduler compares the descriptor's resolved accesses with unfinished submissions, creates conflict and ordering edges, assigns its runtime submission ID and places one node in every applicable resource queue. Queue predecessors and current pool availability are runtime scheduler state; they are not fields in the static graph or facts the requester must provide.

For example, `changeOrderCustomer(orderId, newCustomerId)` identifies an `Order` row and a `Customer` key from arguments. The pinned graph maps `Order.customer` to its foreign key. The resolver obtains the old customer ID or chooses a safe wider scope, then records an order-row write, old-reference release and new-reference use. The scheduler derives conflicts with earlier submissions from those resolved resources. A plain update to an unrelated `Order` field would have a different access set despite using the same entity mapping.

| Scheduling input | Information and current support |
| --- | --- |
| Operation | `OperationId` is required. Snapshot version and idempotency key are future inputs. |
| Transaction | Future execution settings include manager, routed DataSources, propagation, isolation, read-only hint, timeout and rollback rules. |
| Access | The descriptor requires at least one normalized resource key and access mode. The resolver includes old and new values as separate accesses where applicable. |
| Prerequisites | The descriptor carries explicit prerequisite IDs and required outcomes. The scheduler will validate those IDs against accepted submissions at registration. |
| Capacity | Future inputs include executor and peak concurrent connections by pool. |
| Deadlines | Future inputs include a queue deadline covering both kinds of waiting and a separate execution timeout. |

A resource key contains `(physical database, catalog, schema, table, kind, key name, normalized components)`. The current kinds are row, unique key, foreign-key reference and table. An access adds a mode to the key. Normalize component order, types, collation and null behavior according to the database. Two aliases for the same row must converge even if they borrow connections from different pools. Precise range keys are future work. Use a table scope where a conservative cover is valid, or reject the operation.

### Scope resolution

1. Expand every affected primary, secondary, shared and join table. Include potentially changed unique values, dependent rows, cascades and explicitly declared trigger effects.
2. Distinguish known absence from missing information. For a generated ID, protect a known unique key if it covers the conflict, otherwise use a safe wider scope. Delay consumers that need the real ID until it is available and the creator has committed.
3. When old values or affected rows cannot be established reliably, reject by default. An operation may opt into a declared table or range covering every possible effect. A table scope means scheduler ordering within this JVM. It does not issue a database table lock.
4. Deduplicate repeated resources, keeping the strongest required access. Reject unbounded demand, unresolved routing and late expansion after admission. Keep a same-account transfer as one membership and leave its business validity to the application.

### Foreign key rules

Identify a reference by the **referenced parent key and value** across all incoming foreign keys. A child insert or reassignment uses the reference. A parent delete or referenced-key change invalidates it. Uses can overlap. Invalidation conflicts with uses even when ordinary reads may overlap writes.

| Operation | Required resolution |
| --- | --- |
| Create parent, then insert child | If the child requires a particular pending creator, bind that earlier submission with `AFTER_COMMIT`. For an existing parent, register reference use only. |
| Delete child, then delete parent | A parent delete relying on that cleanup requires its successful commit. Ordering alone cannot make an invalid delete succeed. |
| Move a child or change a parent key | Include the affected child row and old and new references. Cover all incoming relationships. |
| Cascade or remove orphans | Include affected writes and deletes for ORM cascades, `CASCADE`, `SET NULL` and removed children. `RESTRICT` and `NO ACTION` imply no automatic cleanup. |
| Self-reference or deferred constraint | Keep work in one physical transaction together. The adapter handles statement order and constraint timing. Reject unsupported cross-transaction cycles. |

## 7. Scheduling algorithm

One coordinator owns the transaction nodes. Each resource queue contains references to those nodes. An operation on several resources executes once, even when it appears in many queues.

| Structure | Responsibility |
| --- | --- |
| Node store | Sequence, immutable descriptor, work, outcome, state, future, memberships and current admission token |
| Conflict index and queues | Find overlapping pending and active work across row, unique, reference, range and table scopes |
| Runtime directed acyclic graph | Predecessors, successors, reasons, outcome requirements and unresolved predecessor counts |
| Ready set | Dependency-ready work awaiting sufficient capacity |
| Reservation ledger | Outstanding worker and per-pool permits by dispatch attempt |
| Bounded terminal history | Status and recent outcomes for explicit prerequisites |

### Operation nodes

Shared `OperationId` and `OperationDescriptor` types live under `org.syv.springaffinity.operation.api`. The `runtime.scheduler.api.TransactionScheduler` interface declares `<T> CompletionStage<T> submit(OperationDescriptor descriptor, Callable<T> work)`. The `runtime.scheduler.impl` package is reserved for future queue coordination through a package template.

The `org.syv.springaffinity.runtime.graph.api.OperationNode` interface exposes a unique runtime `UUID submissionId`, the immutable `OperationDescriptor`, and immutable snapshots of incoming and outgoing node references. The submission ID distinguishes repeated calls of the same `OperationId`. `runtime.graph.impl.DefaultOperationNode` implements the structure. For `B.addDependency(A)`, B records A in its incoming set and A records B in its outgoing set. Duplicate links are ignored; self-dependencies and cycles fail before mutation. `removeDependency` updates both directions. A future coordinator must decide when removal is safe so it preserves ordering barriers.

All node reads and mutations require one coordinator thread or a shared coordinator lock. The node is not independently thread-safe. It provides graph adjacency only; execution, queue membership, completion futures, state transitions, dependency outcomes, failure propagation and retirement remain future work. In particular, an outgoing reference does not by itself mean that its target must fail when the predecessor fails.

### Register atomically

1. Check pending capacity, validate prerequisites and assign a monotonically increasing sequence. Accept only earlier submissions or retained terminal results. Reject future, unknown or expired prerequisite IDs.
2. Find every conflicting predecessor, including earlier waiting work. A table write sees unfinished row and range accesses. Later row work sees the table write. Unique values may connect different row queues.
3. Create edges from earlier to later submissions. Merge duplicate predecessors, retain all reasons and count each predecessor once. The stronger outcome requirement wins.
4. Register all memberships, update each queue and publish the node in the same coordinator operation. A node with no unresolved prerequisites enters the ready set. User code, JDBC, callbacks and potentially blocking dispatch run outside the coordinator lock.

### Decide which requests conflict

| Case | Rule |
| --- | --- |
| Strict account order | Each submission waits for the previous tail, including reads. |
| Write against write | Serialize overlapping resources. |
| Read against write | Serialize when ordered consistency or lock scope requires it. Otherwise rely on the declared database isolation policy. |
| Parallel reads enabled | Track all relevant unfinished readers. A later ordered writer must wait for every conflicting reader. |
| Range overlap uncertain | Use a proven conservative superset or reject. Exact-key lookup cannot establish disjointness. |
| Explicit prerequisite | Apply the required outcome even when the requests touch disjoint resources. |

### Transfers across queues

```text
A1 → A2 ─┐          ┌→ A3
         ├→ T(A,B) ─┤
B1 → B2 ─┘          └→ B3
```

A and B progress independently until the transfer. T waits for A2 and B2, becomes the tail of both queues and executes once. After T finishes and cleanup succeeds, A3 and B3 can overlap. If both previous tails were the same node, T counts one predecessor.

For `T1(A,B)` followed by `T2(B,C)`, T2 waits for T1 through B and for any earlier conflict on C. Later A-only work can proceed after T1. Opposite transfers follow submission order regardless of money-flow direction. The same algorithm handles any number of resources without permanently merging queues.

## 8. Resource management

Waiting nodes consume bounded scheduler storage. Reserve one worker and the entire demand across pools only when dispatch can proceed. Apply the following bounds to each executor E and pool P.

```text
runningOrDispatched(E) ≤ maxThreads(E)
admissionLimit(P) ≤ maximumPoolSize(P) − reservedConnections(P)
sum(reservedDemand(node, P)) ≤ admissionLimit(P)
```

For a one-worker, one-connection task, additional concurrency is bounded by the smaller available permit count. A transfer between two accounts in one local database normally needs one connection. An independent inner transaction can require a second connection while the outer one remains bound. Count peak simultaneous occupancy in each pool.

### Dispatch and fairness

- Select a feasible ready node. Prefer older work and bound how often smaller tasks may bypass a large request. Observe oldest wait age. Do not reserve idle connections for blocked work.
- Reserve all budgets under one decision in stable pool order. If any budget fails, leave zero partial reservations. Attach a token unique to this attempt.
- Use direct handoff to a dedicated database worker. Start with one executor per comparable manager and pool group. Share pool accounting across executors using the same pool. Keep CPU-heavy preparation and remote calls outside these workers.
- On rejected handoff, undo reservations exactly once and follow a documented retry or rejection policy. Ignore duplicate or stale callbacks. Forbid caller execution and silent discard.
- A worker retains its permit until its task exits. Complete user continuations outside the lock, preferably on a separate callback executor.

### Initial sizing

Measure arrival rate, transaction duration, connection occupancy, database CPU, lock waits and acquisition delays. For single-connection work, begin with maximum workers at or below the effective connection budget. Choose core workers near steady demand and test candidate maxima under load. Allocate database-wide limits across instances with headroom for system and unmanaged traffic.

Use measurements to tune settings. Automatic resizing would need a separate policy and atomic changes to the reservation ledger. Observations of idle connections alone cannot guarantee availability.

## 9. Transaction lifecycle

```text
VALIDATED → WAITING_DEPENDENCY → WAITING_CAPACITY → DISPATCHED → RUNNING
RUNNING → COMMITTED / ROLLED_BACK / UNKNOWN → cleanup and reconciliation
Waiting work → CANCELLED / EXPIRED / REJECTED → safe retirement
```

Skip a wait when its condition is already satisfied. Track dependency waiting, capacity waiting, handoff and transaction time through cleanup separately. The queue deadline covers the first two. Use finite acquisition, statement, lock and transaction timeouts. A running timeout or interruption does not prove the database has stopped.

### Edge outcomes

`OperationDescriptor.prerequisites()` declares these outcomes for explicit dependencies. The scheduler will apply them to runtime edges. Ordinary queue order needs confirmed completion and cleanup. A dependency on the predecessor's result needs a confirmed commit.

| Requirement | Confirmed commit after cleanup | Confirmed rollback after cleanup | Cancelled before execution |
| --- | --- | --- | --- |
| `AFTER_COMPLETION` | Proceed | Proceed | Proceed once earlier ordering barriers clear |
| `AFTER_COMMIT` | Proceed | Apply successor failure policy | Apply successor failure policy |

A transfer ordered behind a deposit can read the resulting balance after either confirmed outcome. A transfer that explicitly requires that deposit must fail or be cancelled if the deposit rolls back. Rejected or expired prerequisites cannot satisfy a commit requirement.

### Completion and cancellation

1. Start the physical transaction on the admitted worker. Keep SQL and row access in a consistent order where possible. Avoid waiting inside a transaction for a child task, another future or another scheduler permit.
2. Apply Spring rollback rules. Record the physical outcome through transaction synchronization and the transaction wrapper. Neither a normal return nor an exception alone establishes commit or rollback.
3. Wait for the outer transaction call to finish and verify cleanup. For a known, cleaned-up outcome, release the appropriate reservations and resource ownership, update successors and retire memberships atomically. Complete the caller's future outside the lock. Never run successors inside transaction callbacks.
4. If the outcome or release remains uncertain, quarantine affected resources and retain unresolved accounting until reconciliation. Surface the uncertainty to the caller. Never infer rollback from a disconnect or automatically replay unknown work.

**Cancellation example.** In `A1 → T → A3`, cancelling a waiting T completes its caller as cancelled. Retain a non-executable barrier until A1 finishes so A3 cannot overtake A1. Preserve every affected queue for a cancelled transfer. Expiry follows the same rule. Count barriers against storage limits.

If dispatch races with cancellation, atomically decide whether withdrawal is still possible. Once dispatched, retain reservations until handoff is safely withdrawn or execution finishes. Running cancellation is best effort.

**Retries and recovery.** Default to no automatic retry. After confirmed rollback and release, any retry needs idempotency, a defined queue position, bounded backoff and a retry limit. Never move retried work ahead of accepted successors silently. Stop accepting work on shutdown, drain within a deadline and safely cancel pending nodes. Record unresolved outcomes for reconciliation. In-memory history cannot provide durable restart guarantees.

## 10. Java and Spring API

Proposed modules are `spring-affinity-core` for resolution, scheduling and metrics, `spring-affinity-spring` for transaction integration and DataSource registration, and a later Boot starter for automatic configuration. Keep the current application as an integration fixture.

### Caller contract

The implemented request package is `org.syv.springaffinity.request`: `api` contains `EntityIdentity`, `RequestMetadata`, `SchedulingRequest<B,T>` and `RequestMetadataExtractor<R>`; `impl` contains `ExplicitRequestMetadataExtractor` and `ServerApiRequestMetadataExtractor<B>`. Both request and runtime packages use the shared types in `operation.api`. Metadata contains a nonblank, server-registered operation ID and one or more uniquely named entity roles with non-null IDs. The operation ID must distinguish overloads in the registry. The body and IDs must remain stable until resolution; the API defensively copies the entity list but cannot copy arbitrary application objects. Neither extractor executes the work. Request capture and the `OperationDescriptor` value type exist; binding to `DependencyMetadata`, dynamic access resolution, operation registration and descriptor construction by a resolver remain proposed.

The `resolution.api.OperationResolver` template declares `OperationDescriptor resolve(SchedulingRequest<?, ?> request, DependencyMetadata staticMetadata)`. Its `resolution.impl.DefaultOperationResolver` implementation throws `UnsupportedOperationException` until metadata binding, coverage validation and descriptor construction are implemented.

**Metadata supplied with the request.** An internal caller already knows its operation and affected entities:

```java
RequestMetadata metadata = new RequestMetadata(new OperationId("account.transfer"), List.of(
        new EntityIdentity("source", Account.class, sourceId),
        new EntityIdentity("destination", Account.class, destinationId)));
SchedulingRequest<TransferBody, TransferResult> request =
        new SchedulingRequest<>(metadata, body, () -> accountService.transfer(body));
RequestMetadata extracted = new ExplicitRequestMetadataExtractor().extract(request);
```

**Metadata built by a predefined server API.** The external client sends `TransferBody`; the server implementation owns the operation ID and maps its known fields to identities before handing the resulting request to the future descriptor resolver:

```java
ServerApiRequestMetadataExtractor<TransferBody> extractor =
        new ServerApiRequestMetadataExtractor<>(new OperationId("account.transfer"),
                body -> List.of(
                        new EntityIdentity("source", Account.class, body.sourceId()),
                        new EntityIdentity("destination", Account.class, body.destinationId())));
SchedulingRequest<TransferBody, TransferResult> request = SchedulingRequest.fromServerApi(
        body, () -> accountService.transfer(body), extractor);
// Next: resolve request.metadata() and request.body() into OperationDescriptor.
```

This server mapping is explicit for a known API contract. It does not parse arbitrary request content or trust a client-provided operation ID. Before scheduling, the future resolver must validate the ID against the operation registry and bind every entity identity and access to the selected metadata snapshot.

`Callable<T>` is the deferred execution contract because it returns a value and can throw. `SchedulingRequest.fromRunnable(metadata, body, runnable)` adapts a no-result action. Do not execute work during extraction. A scheduler submission should return `CompletionStage<T>` for the eventual result; accepting an already running `Future` or `CompletableFuture` as the work would lose control over admission and transaction timing.

The scheduler API below remains proposed and is separate from the implemented request envelope:

```java
public record Submission<T>(NodeId nodeId, CompletionStage<T> completion) {}

public interface AffinityScheduler {
    <T> Submission<T> submit(OperationDescriptor descriptor, Callable<T> work);
    CancelResult cancel(NodeId nodeId);
    NodeSnapshot status(NodeId nodeId);
    QueueSnapshot queue(ResourceKey resource);
}
```

These are proposed signatures. Here `NodeId` identifies a runtime submission, distinct from `DependencyMetadata.NodeId`. A validated builder or resolver produces the descriptor. The callable is synchronous. Diagnostic snapshots are immutable. Unknown and retired IDs return explicit results. There is no public queue merge or arbitrary node removal.

### Internal coordinator contract

| Operation | Responsibility |
| --- | --- |
| `register(descriptor, work)` | Add all memberships and ordering edges atomically. |
| `tryAdmit()` | Return a unique admission token only when all budgets fit. |
| `dispatchFailed(admission, cause)` | Reverse the matching attempt and reject or requeue. |
| `completeAfterCleanup(admission, result)` | Apply confirmed outcome, preserve unresolved barriers and update successors exactly once. |
| `expireWaiting(now)` | Withdraw expired work without breaking order. |

### Spring integration

Application configuration enables the proposed discovery and scheduler infrastructure through [the startup enabling annotation](#startup-lifecycle-and-enabling-annotation). Annotation graph construction precedes ordinary application bean instantiation. Request interception and worker execution become available only after the selected metadata, operation bindings and capacity are ready. This startup lifecycle is proposed separately from the existing manual collectors.

Begin with an explicit facade and a worker-side `TransactionTemplate` or `PlatformTransactionManager` wrapper. Resolve attributes on the target method with `TransactionAttributeSource` and apply rollback rules in the worker. Reject submissions from active caller transactions and synchronous nested scheduling from scheduled work. Keep transaction ownership in one layer.

For supported repository operations, derive access from known contracts and argument bindings. For other operations, provide an `AccessResolver` extension or proposed declarations such as `@ReadsEntity`, `@WritesEntity`, `@ReadsRange` and `@WritesRange`. These are proposed library annotations. A later proxy adapter must verify advisor order, external proxy invocation, self-invocation behavior and rollback semantics before enabling annotation-driven dispatch.

## 11. Configuration and monitoring

Illustrative values for a single local database. Validate against the actual DataSource and workload before use.

```yaml
spring:
  affinity:
    max-pending: 1000
    queue-timeout: 30s
    unknown-access: REJECT
    metadata:
      sources: [JPA, DATABASE]
      parallel-extraction: true
    executors:
      db:
        core-threads: 4
        max-threads: 8
        queue-capacity: 0
    pools:
      primary:
        reserved-connections: 2
        admission-limit: 8
```

The proposed `metadata.sources` setting accepts `[JPA]`, `[DATABASE]` or `[JPA, DATABASE]`. `parallel-extraction` permits concurrent collection when both are selected; it has no effect with one source. These settings describe proposed orchestration, not implemented configuration. Disabled sources do not count as collection failures.

With these values, the primary pool needs at least ten connections. The admission limit is eight even if the underlying pool is larger. Only operations with a validated complete scope may enter the scheduler.

For executor `E`, `runningOrDispatched(E) ≤ maxThreads(E)`. For pool `P`,
`admissionLimit(P) ≤ maximumPoolSize(P) − reservedConnections(P)` and total reserved
demand across admitted nodes must not exceed `admissionLimit(P)`. A one-worker,
one-connection task is bounded by the smaller available permit count. Multi-pool and
nested propagation use a per-node peak-demand vector, not one global minimum.

- **Startup checks.** Resolve managers, routes, executors and pool maxima. Reject negative reserves, invalid thread ranges, nonpositive budgets, excess admission limits and operations whose full demand can never fit. A zero handoff queue is intentional.
- **Additional settings.** Define executor keep-alive and rejection behavior, pool acquisition timeout, read/write policy, database connection budget and instance coordination mode. Validate provider settings instead of duplicating their configuration.
- **Measurements.** Record pending counts by reason, oldest wait, bypass count, worker reservations, pool reservations, actual active/idle/pending connections, handoff and cleanup durations, throughput and p95/p99 latency.
- **Diagnostics.** Count expirations, rejections, cancellations, rollbacks, deadlocks and unknown outcomes. Track conflict-key cardinality and storage bounds. Trace submission ID, manager, pool, transitions and hashed resource keys without raw customer identifiers.

## 12. Implementation roadmap

**Phase** describes delivery order. **Priority** describes the behavior required for a supported operation. The proposed discovery phase and the original six phases share one test plan. A completed static graph alone does not complete Phase 0.

| Phase | Deliverable | Evidence required to advance |
| --- | --- | --- |
| 0 · Discovery, proposed | Implement the enabling annotation, complete configured entity discovery and annotation graph construction before ordinary bean instantiation. Add independent database collection, optional parallel extraction and deterministic composition with Spring operation/configuration metadata. Resolve one real operation in each source mode and gate admission on final readiness. | [D1–D12](#discovery-checks), including lifecycle fixtures and a PostgreSQL fixture where database metadata is selected. |
| 1 · Core model | Descriptors, normalized keys, conflict index, bounded node store, typed edges and state transitions | Simulate [A1–A5 and A9–A11](#runtime-scenarios) with controlled completion events. Check which nodes become ready and reject unsupported effects. |
| 2 · Atomic dispatcher | Worker and pool permits, direct handoff, feasible selection, fairness, shutdown | Run A1–A6 and A8 on real workers, including registration, cancellation and rejection races. |
| 3 · Spring adapter | Worker transaction wrapper, routing, rollback rules, synchronization and cleanup | A7, A9 and A10 with actual transaction outcomes and thread checks. |
| 4 · PostgreSQL integration | Testcontainers, fixed Hikari limit and failure injection | [Database and release checks](#database-and-release-checks), including pool exhaustion and leak detection. |
| 5 · Propagation decision | Implement bounded nested behavior or document explicit rejection | Prove that outer concurrency equal to pool size cannot cause indefinite inner waits. |
| 6 · Load and tuning | Repeatable baselines, realistic contention, worker and pool sweeps | Publish measured defaults, tail latency, waiting and failure behavior. |

### Priority coverage

The following groups preserve the original priority assignments. Catalog IDs locate the relevant inputs. Some groups also require coordinator behavior that has no standalone metadata row.

| Priority | Feature groups | Catalog IDs and design sections |
| --- | --- | --- |
| P0 | Entity and table mapping · Simple, composite and derived identity · Row writes and multi-resource operations · Unique constraints | 01–07, 14, 18, 20, 26, 28 |
| P0 | Explicit commit prerequisites · Reads, isolation and pessimistic locks | 17, 19, 25, 36, 39–41 and [edge outcomes](#edge-outcomes) |
| P0 | Parent creation · Parent invalidation · Cleanup before deletion · Reference reassignment | 08, 13 and [foreign key rules](#foreign-key-rules) |
| P0 | Transaction boundaries and routing · Outcomes and cancellation · Capacity and deadlines · Local checks, read-only hints and optimistic versions | 15, 24, 27–29, 37–46, 48–49, 52–57 and [lifecycle](#9-transaction-lifecycle) |
| P1 | Bulk, native and range access · Inverse associations and joins · Cascades and orphan removal · Generated IDs, self-references and deferred constraints · Additional propagation modes | 09–12, 16, 21–23, 30–35 and [scope resolution](#scope-resolution) |
| P2 | Parallel reads and precise range overlap · Pool observations and multi-instance coordination | 17, 19, 21, 47, 50–51, 55 and [conflict rules](#decide-which-requests-conflict) |

Basic metrics support verification from the start. Using observations to refine admission or coordinating multiple instances remains later work.

## 13. Acceptance tests

The existing static graph checks can be run with `./gradlew test --tests '*StaticDependencyGraphTests'`. The following are proposed acceptance criteria. They do not report completed test runs.

### Discovery checks

| ID | Fixture | Expected result |
| --- | --- | --- |
| D1 | Two Java types sharing one table, a secondary table and a composite ID | Resolve shared physical identity, all accessed tables and correct component order. |
| D2 | A schema-only unique index and a foreign key missing from the ORM model | Identify the JDBC source. Produce the distinct row, reference and unique resources in the [order example](#worked-example). |
| D3 | A class-level transaction definition, a method override and a DataSource alias | Resolve the effective manager, routing, physical namespace, worker target and pool demand. |
| D4 | An opaque procedure or unavailable old reference value | Explain the missing fact and reject before execution, or apply a declared safe wider scope. |
| D5 | Contradictory metadata, failure of a selected collector or a refresh changing key identity | Reject incomplete publication without silently changing source mode. Keep existing work on its pinned snapshot and require compatible keys or a drain. |
| D6 | JPA-only mode with database catalog extraction disabled | Produce a standalone JPA snapshot without invoking the database collector. Resolve a declared, fully covered operation; report schema-only facts as unknown and reject uncovered operations. |
| D7 | Database-only mode with no entities or `EntityManagerFactory` | Produce a standalone schema snapshot. Resolve an operation with physical table/column bindings; do not invent ORM behavior. |
| D8 | Both collectors enabled, with controlled delays and reversed completion order | Demonstrate overlapping extraction. Obtain the same normalized graph and provenance as sequential collection, retain source-only facts, and publish only after both succeed and validation passes. |
| D9 | Every static collector implementation exercised through `DependencyMetadataCollector` | Verify stable unique source IDs, immutable non-null snapshots, independent endpoint coverage, propagated failures and cleanup of acquired resources. Ensure request values and runtime observations never enter static metadata. |
| D10 | Proposed enabling annotation with configured packages/classes, entities without bean definitions and ordinary application beans whose constructors record creation | Discover the complete configured entity set and publish the annotation graph before those constructors execute. Discovery must not invoke application factories, constructors or getters, initialize entity classes, instantiate an `EntityManagerFactory` or open a JDBC connection. |
| D11 | Early annotation graph available while selected database collection or capacity validation is delayed or fails | Keep request admission closed until all selected inputs validate. Database-only mode skips annotation discovery; JPA-only mode still waits for execution infrastructure. A selected-source failure never silently enables partial scheduling. |
| D12 | Explicit naming rules, quoted names, composite keys, overrides, unsupported mappings and all three constraint modes | Preserve paired physical columns, synthetic owner-leg identity and annotation provenance. Preserve quoted names, omit `constraintDeclared` for `PROVIDER_DEFAULT`, and reject unresolved coverage before admission. |

### Runtime scenarios

| ID | Scenario | Required observation |
| --- | --- | --- |
| A1 | Same-account and disjoint writes | Preserve submission order for one account. Demonstrate simultaneous progress on independent accounts. |
| A2 | Transfer across two queues | Wait for both chains, execute exactly once and allow independent successors to overlap again. |
| A3 | Concurrent registration, overlapping and opposite transfers | Never miss a membership, duplicate a predecessor count or introduce a cycle. |
| A4 | Cancel or expire a middle node or transfer | Preserve earlier ordering on every queue. Fail successors requiring the cancelled commit. |
| A5 | Multiple readers and broad scopes | An ordered writer waits for every conflicting reader. Detect table, range and unique conflicts across unequal row keys. |
| A6 | Blocked work, multi-pool admission and rejection | Blocked work owns zero permits. Reservations are all-or-nothing. Stale or duplicate callbacks cannot leak or double-release. |
| A7 | Commit, rollback and ambiguous completion | Callbacks before cleanup cannot release successors. Unknown outcomes cannot satisfy commit prerequisites or bypass reconciliation. |
| A8 | Sustained transfers connecting independent queues | Hold worker, connection, deadline and storage bounds. Verify fairness, shutdown and bounded retention of outcomes and barriers. |
| A9 | Parent creation and child use | Child waits for creator commit and fails on creator rollback. Existing-parent uses may overlap and block invalidation. |
| A10 | Cleanup, parent deletion and reassignment | Require successful cleanup where needed. Preserve FK enforcement. Include old and new references on reassignment. |
| A11 | Cascades and join-table writes | Register all affected scopes before admission or reject unsupported effects explicitly. |

### Database and release checks

- Exercise PostgreSQL row conflicts, disjoint rows, uniqueness, pessimistic locks, rollback-only `REQUIRED`, generated keys, SQL deadlocks and lock timeouts. Verify Spring begins work on the admitted worker and never transfers an active caller transaction.
- Inject executor rejection, unmanaged pool exhaustion, connection acquisition failure, timeout, cancellation and shutdown. Verify no leaked permits, leaked connections or indefinitely blocked workers. Confirm safe handling of unresolved database outcomes.
- Compare scheduled and unscheduled execution with the same operations, pool sizes and conflict rates. Report throughput, p95/p99 latency, connection occupancy, Hikari pending acquisitions, database lock waits, bypasses and peak memory at the pending limit.
- Document supported propagation, declaration requirements, conservative fallbacks and recovery limits. For deferred features, verify explicit rejection before claiming support. Require the applicable invariants to hold under failure before release.

## 14. References

### Consolidated material

This specification incorporates the 57-row dependency catalog, runtime descriptor,
discovery order, access and capacity rules, static graph identity and collector contract,
multi-resource queue behavior, transaction lifecycle, API proposal, configuration,
implementation gates and acceptance scenarios. It records the proposed design, not a
claim that those scheduler components are implemented. The focused annotation collector
and Spring bean-definition relation prototype are described in the implementation summary
and source references above.

### Technical references from the original documents

- [Jakarta Persistence 3.2](https://jakarta.ee/specifications/persistence/3.2/jakarta-persistence-spec-3.2.html) and [Spring Data JPA locking](https://docs.spring.io/spring-data/jpa/reference/jpa/locking.html)
- [Spring transaction annotations and proxy behavior](https://docs.spring.io/spring-framework/reference/data-access/transaction/declarative/annotations.html) and [transaction propagation](https://docs.spring.io/spring-framework/reference/data-access/transaction/declarative/tx-propagation.html)
- [Spring programmatic transactions](https://docs.spring.io/spring-framework/reference/data-access/transaction/programmatic.html) and [transaction synchronization](https://docs.spring.io/spring-framework/docs/current/javadoc-api/org/springframework/transaction/support/TransactionSynchronization.html)
- [JDK ThreadPoolExecutor](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/util/concurrent/ThreadPoolExecutor.html), [Spring ThreadPoolTaskExecutor](https://docs.spring.io/spring-framework/docs/current/javadoc-api/org/springframework/scheduling/concurrent/ThreadPoolTaskExecutor.html) and [HikariCP configuration](https://github.com/brettwooldridge/HikariCP)

[Back to contents](#contents)
