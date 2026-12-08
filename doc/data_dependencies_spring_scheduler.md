# RDBMS DEPENDENCIES AND RESOURCE RESTRICTIONS FOR A SPRING/JAVA TRANSACTION SCHEDULER

## Scope
This version is intentionally limited to:

1. RDBMS entity and relational dependencies available from JPA/ORM metadata or the database schema.
2. Runtime entity identifiers and read/write access scopes.
3. Spring transaction boundaries, propagation, isolation, locking, commit, and rollback.
4. Configured thread-pool and JDBC connection-pool limits.

Business dependencies such as approval, source-of-funds validation, client status, or daily limits are outside the current implementation unless they are represented by an RDBMS row, key, constraint, or explicitly declared data-access scope.

## Important distinction
- A dependency controls ordering or mutual exclusion between transactions.
- A restriction controls whether another transaction may be admitted to an executor or connection pool.
- ORM metadata defines a dependency template. Runtime identifiers instantiate the actual dependency, for example Account/100 instead of only Account.
- An association annotation alone does not prove that two requests conflict. The scheduler also needs each request's read/write operation and runtime key.

## CONSOLIDATED DEPENDENCY AND RESTRICTION TABLE

| Category | Dependency or restriction | Metadata / code source | Runtime value or parameter | Scheduler treatment | Qualification |
|---|---|---|---|---|---|
| Entity mapping | Entity-to-table mapping | @Entity, @Table, JPA Metamodel, Hibernate mapping metadata | Entity class, table, schema, catalog, DataSource key | Normalize Java operations to physical database resources | Different entities may map to the same table |
| Entity mapping | Secondary table | @SecondaryTable, @SecondaryTables | Entity ID plus secondary table | Include all written/read tables in the access set | A single entity operation may touch several tables |
| Entity mapping | Inheritance/shared table | @Inheritance, @DiscriminatorColumn, provider metadata | Concrete entity type and ID | Detect conflicts through the actual shared table/row | Java types alone are not safe conflict keys |
| Row identity | Simple primary key | @Id, EntityManagerFactory.getMetamodel() | Runtime ID | Build a row key such as DataSource/Table/PK | Primary conflict key for row-level scheduling |
| Row identity | Composite primary key | @EmbeddedId or @IdClass | All runtime key components | Build one canonical composite row key | Every component must participate in equality and hashing |
| Row identity | Derived identity | @MapsId, ID association mapping | Parent ID plus dependent key | Link dependent row identity to the parent identity | Requires resolved runtime parent ID |
| Alternate identity | Unique column/business key represented in RDBMS | @Column(unique=true), @Table(uniqueConstraints=...), schema unique constraint/index | Runtime unique value(s) | Create a unique-key conflict resource for inserts/updates | ORM annotations may not include constraints created only in DDL; schema introspection may be required |
| Foreign key | Owning to-one relationship | @ManyToOne or owning @OneToOne with @JoinColumn/@JoinColumns | Child ID and referenced parent ID | Model create/use and delete/use ordering on the referenced row | FK existence does not serialize every parent and child operation |
| Foreign key | Inverse collection relationship | mappedBy on @OneToMany or inverse @OneToOne | Parent ID and affected child IDs | Use owning-side FK metadata; expand only to runtime children actually accessed | The inverse collection is not itself a database FK column |
| Join table | Many-to-many or unidirectional collection | @ManyToMany, @JoinTable, @ElementCollection, provider metadata | Both endpoint IDs or collection-owner ID | Treat join-table row insert/delete as a write to its composite key | Updating unrelated join rows can normally run concurrently |
| Referential action | Cascade persist/merge/remove | cascade on relationship annotations | Actual entity graph reached by the operation | Expand the transaction write set to cascaded entities | Cascade metadata describes possible operations; the runtime graph determines actual rows |
| Referential action | Orphan removal | orphanRemoval=true | Removed child IDs | Add child delete operations to the write set | Requires knowing which children were removed before execution |
| Database constraint | Foreign-key existence | ORM join metadata and/or JDBC DatabaseMetaData/schema catalog | Parent and child runtime keys | A child insert/update depends on a committed referenced parent; parent delete conflicts with child use | Database constraint remains the final enforcement mechanism |
| Database constraint | Unique constraint | ORM metadata and/or schema catalog | Candidate unique values | Serialize or deduplicate competing writes to the same unique-key resource | Different PKs can still conflict |
| Database constraint | NOT NULL/CHECK constraint | @Column(nullable=false), @Check/provider metadata, schema catalog | Proposed column values | Validate or classify locally if desired; normally not a cross-transaction DAG edge | Check constraints can reference multiple columns; database-specific expressions may not be safely parsed |
| Generated identity | Database-generated PK | @GeneratedValue and provider metadata | ID unavailable before insert, then generated ID | Use a temporary request key before insert; publish the real row key only after it is known | A dependent request cannot be keyed by the generated ID until it is returned |
| Access mode | Read of a known row | Repository method contract, EntityManager.find, declared @Reads resource, or intercepted SQL | DataSource/Table/PK | Read-read may run concurrently; read-write handling depends on isolation/declared consistency | JPA mapping does not reveal every method's read set |
| Access mode | Write of a known row | save/delete contract, dirty tracking, declared @Writes resource, or intercepted SQL | DataSource/Table/PK | Write-write conflicts; order or hold one transaction until the other completes | Dirty checking discovered only during execution is too late for pre-admission unless declared earlier |
| Access mode | Read-write conflict | Comparison of normalized read and write sets | Same resource key | Add an edge when the reader requires an ordered version; otherwise rely on configured isolation/locking | The library needs an explicit policy; not every ordinary read must block a writer |
| Access mode | Insert against unique key | Insert operation plus unique metadata | Unique resource value | Competing inserts/updates with the same value conflict | PK-only comparison misses this conflict |
| Access mode | Range/predicate access | Derived-query metadata, @Query/native SQL parsing, Criteria query inspection, or explicit @ReadsRange declaration | Predicate/range values | Represent a predicate resource and compare overlapping ranges | General SQL predicate overlap cannot be inferred reliably in all cases |
| Access mode | Bulk JPQL/SQL update or delete | @Modifying @Query, EntityManager bulk operation, JdbcTemplate/native SQL, or explicit declaration | Table/predicate and parameters | Treat as table/range write unless a narrower key set is proven | Bulk operations bypass normal per-entity dirty tracking |
| Access mode | Native SQL/stored procedure | @Query(nativeQuery=true), JdbcTemplate, SimpleJdbcCall, stored-procedure metadata, or explicit declaration | Tables, keys, and parameters | Require declared read/write resources or conservative table-level conflict | ORM relationship metadata is insufficient for hidden SQL effects |
| Locking | Optimistic version | @Version | Row ID plus expected version | Allow overlap if desired; detect stale write and retry/fail according to policy | @Version detects a conflict after execution; it does not prevent connection occupancy |
| Locking | Pessimistic/entity lock | Spring Data @Lock, LockModeType, EntityManager lock/find/query lock mode | Locked row/range | Treat the locked resource as exclusive for scheduler ordering | Actual database lock scope can be broader than the entity row |
| Locking | Canonical multi-resource order | Scheduler configuration | Ordered list of DataSource/Table/Key resources | Acquire scheduler resource permits in deterministic order | Reduces scheduler-created cycles; database deadlocks remain possible from undeclared access |
| Transaction | Transaction boundary | Spring @Transactional, TransactionTemplate, TransactionInterceptor/TransactionAttributeSource | Invoked method, transaction manager, current transaction context | Build one execution unit per physical transaction boundary | Self-invocation or calls outside the proxy can prevent annotation interception |
| Transaction | Atomic multi-row operation | Actual transaction boundary plus declared read/write set | All rows touched by the transaction | Schedule the transaction as one DAG node; do not release intermediate rows before completion | Internal method calls are not separately committed when they join the same transaction |
| Propagation | REQUIRED | @Transactional(propagation=REQUIRED), default | Existing transaction present or absent | Join the current physical transaction; otherwise create one | Joined scopes share the outer commit outcome and normally one bound connection per DataSource |
| Propagation | REQUIRES_NEW | @Transactional(propagation=REQUIRES_NEW) | Suspended outer transaction plus new inner transaction | Create a separate DAG/commit unit and budget an additional connection while the outer connection may remain held | Pool starvation is possible if every outer transaction waits for an inner connection; reserve capacity conservatively |
| Propagation | NESTED | @Transactional(propagation=NESTED) and transaction-manager capability | Savepoint inside the physical transaction | Keep one physical DAG node; model the nested scope as a savepoint, not an independently committed prerequisite | Common JDBC behavior uses savepoints; support depends on the transaction manager and driver |
| Propagation | SUPPORTS | @Transactional(propagation=SUPPORTS) | Whether a transaction already exists | Join when present; otherwise treat DB work as nontransactional/autocommit operations | Connection demand depends on actual DB calls |
| Propagation | NOT_SUPPORTED | @Transactional(propagation=NOT_SUPPORTED) | Suspended current transaction | Suspend the transaction; account separately for any nontransactional DB access | The suspended transaction may continue holding its connection depending on transaction manager/resource behavior |
| Propagation | MANDATORY | @Transactional(propagation=MANDATORY) | Current transaction required | Reject execution when no current transaction exists; otherwise join | It does not create a new transaction |
| Propagation | NEVER | @Transactional(propagation=NEVER) | No current transaction allowed | Reject execution when a transaction exists | Any DB access is nontransactional/autocommit |
| Isolation | Transaction isolation | @Transactional(isolation=...), TransactionDefinition, DataSource default | Isolation level per transaction | Adjust conflict policy for reads, predicates, and locks; store it in the node descriptor | Exact anomaly/lock behavior is database-specific |
| Transaction hint | readOnly | @Transactional(readOnly=true) | Boolean flag | Classify expected access as read-only and reject/flag declared writes if library policy requires | In Spring this is generally a hint, not a universal database-enforced prohibition |
| Transaction limit | Transaction timeout | @Transactional(timeout=...), TransactionDefinition | Timeout duration | Bound execution/wait time and fail the node on timeout | Scheduler queue wait and transaction execution timeout should be configured separately |
| Outcome | Successful commit | TransactionSynchronization.afterCommit/afterCompletion status or @TransactionalEventListener(AFTER_COMMIT) | Physical transaction ID and completion status | Release success-dependent nodes only after committed status | beforeCommit is not sufficient because rollback can still occur |
| Outcome | Rollback/failure | TransactionSynchronization.afterCompletion status, rollback rules, exception outcome | Physical transaction ID and cause | Release resource permits, but mark success-dependent nodes failed/cancelled/retriable according to policy | A rolled-back prerequisite must not be treated as satisfied |
| Outcome | Rollback rules | @Transactional rollbackFor/noRollbackFor and transaction attributes | Exception type and rollback-only status | Determine node outcome from the actual completion status, not only the thrown exception | A caught exception or rollback-only marker can still change the final outcome |
| Routing | DataSource/transaction-manager affinity | @Transactional(transactionManager=...), @Qualifier, AbstractRoutingDataSource lookup key, library configuration | DataSource/pool key | Route the task and charge connection permits to the correct pool | The routing key must be resolved before admission to enforce the correct pool limit |
| Thread pool | Core thread count | ThreadPoolTaskExecutor.corePoolSize or ThreadPoolExecutor corePoolSize | Configured integer | Capacity/tuning input; not the hard concurrency limit when the pool may grow | With a queue, task-creation behavior depends on queue fullness |
| Thread pool | Maximum thread count | ThreadPoolTaskExecutor.maxPoolSize or ThreadPoolExecutor maximumPoolSize | Configured integer | Hard local worker ceiling; maintain an executor permit count | An unbounded queue can make maxPoolSize ineffective because work remains queued after core threads are busy |
| Thread pool | Work-queue capacity | ThreadPoolTaskExecutor.queueCapacity or BlockingQueue capacity | Configured integer | Bound admitted-but-not-running tasks and apply backpressure/rejection when full | An unbounded queue defeats the scheduler's bounded-work objective |
| Thread pool | Rejection policy | RejectedExecutionHandler | ABORT, CALLER_RUNS, DISCARD, or custom policy | Prefer an explicit failure/backpressure policy; never silently lose dependency nodes | CallerRuns executes on the submitting thread and can bypass expected executor isolation unless handled deliberately |
| Thread pool | Active worker count | ThreadPoolTaskExecutor/ThreadPoolExecutor runtime metrics | activeCount, poolSize, queueSize | Dynamic admission signal; submit only when execution permits are available | Metrics are observations and can change immediately; permits must provide atomic admission control |
| Connection pool | Maximum pool size | HikariCP maximumPoolSize or equivalent DataSource configuration | Configured integer per DataSource | Hard local connection budget before any reserved margin | This includes idle and in-use connections in HikariCP |
| Connection pool | Reserved connection margin | Library configuration, for example reservedConnections | Configured integer per DataSource | Scheduler admission limit = maximumPoolSize - reservedConnections | Reserve is a library policy, not a HikariCP setting; it protects health/admin/unmanaged DB work |
| Connection pool | Minimum idle | HikariCP minimumIdle or equivalent | Configured integer | Monitoring/warm-capacity input only; do not treat it as schedulable capacity | It is not the maximum number of usable connections |
| Connection pool | Current pool state | HikariPoolMXBean/Micrometer/provider metrics | active, idle, total, pending/waiting | Reconcile permits and detect external/unmanaged connection consumption | Metrics alone are not an atomic reservation mechanism |
| Connection pool | Connection acquisition timeout | HikariCP connectionTimeout or equivalent | Duration | Fail fast if scheduler estimates are wrong; record capacity failure | It should not be the primary admission-control mechanism because a blocked worker still occupies a thread |
| Connection pool | Connection demand per physical transaction | Propagation analysis plus declared DataSource set | Usually one connection per active transaction per DataSource; higher for concurrent/nested independent scopes | Reserve the calculated permits before submitting the DB phase | Lazy acquisition and provider behavior mean this is a conservative scheduling estimate |
| Connection pool | Multiple DataSources | Routing metadata plus pool configuration | Permit budget for each DataSource | A task must obtain permits for every pool it can hold concurrently, in deterministic order | One global connection count is incorrect when pools are independent |
| Database limit | Database-wide connection budget | Database/server configuration plus application configuration | DB maximum minus reserved system connections, divided/allocated across instances | Cap the sum of per-instance pool budgets | A scheduler inside one JVM cannot observe or control other application instances without shared coordination |
| Scheduler queue | Maximum waiting transactions | Library configuration | maxPendingTransactions | Reject/backpressure before unbounded DAG or memory growth | This is separate from the executor's work queue; dependency-blocked tasks should not consume executor threads |
| Scheduler wait | Dependency wait timeout | Library configuration | dependencyWaitTimeout | Fail/cancel a node that cannot become runnable within the configured period | Must not be confused with @Transactional timeout, because the DB transaction should not start while merely waiting in the DAG |

## MINIMUM RUNTIME DESCRIPTOR FOR EACH INCOMING REQUEST

The scheduler should reduce an incoming call to a descriptor similar to this:

```text
TransactionNode
  nodeId
  transactionManagerKey
  dataSourceKeys[]
  propagation
  isolation
  readOnly
  transactionTimeout
  readResources[]
  writeResources[]
  uniqueResources[]
  predicateResources[]
  connectionDemandByPool
  targetExecutor
  dependencyWaitTimeout
```

Each concrete resource should contain enough data to compare two requests:

```text
ResourceKey
  dataSourceKey
  schema
  table
  resourceType = ROW | UNIQUE_KEY | FOREIGN_KEY | RANGE | TABLE
  keyName
  normalizedRuntimeValue
  accessMode = READ | WRITE
```

## ANNOTATION AND METADATA EXTRACTION ORDER

1. Read JPA static metadata from EntityManagerFactory.getMetamodel() and provider mapping metadata.
2. Read schema-only PK, FK, unique, and constraint details through JDBC DatabaseMetaData or a database-specific catalog adapter when ORM metadata is incomplete.
3. Read transaction attributes through Spring TransactionAttributeSource, not by scanning only method annotations; this preserves class-level and composed annotations.
4. Resolve runtime entity IDs and relationship IDs from method arguments before submitting the transaction.
5. Obtain declared read/write scope from known repository operations, SQL inspection where reliable, or library annotations such as @ReadsEntity, @WritesEntity, @ReadsRange, and @WritesRange.
6. Treat native SQL, stored procedures, bulk DML, or unresolved dynamic queries conservatively as declared range/table resources.
7. Resolve DataSource/transaction-manager routing before charging connection permits.

The custom annotations in item 5 are proposed library metadata, not existing Spring Data annotations. JPA annotations describe mapping and identity; they do not state the complete read/write set of an incoming service method.

## ADMISSION AND RELEASE RULES

1. Build the complete transaction node before starting @Transactional work. Dependency-blocked nodes remain in the scheduler DAG and do not occupy a worker thread or JDBC connection.
2. Compare normalized resources. READ/READ does not create an exclusive edge. WRITE/WRITE conflicts. READ/WRITE creates an edge only under the configured consistency policy or declared ordered-read requirement.
3. A runnable node must obtain both an executor permit and all required connection-pool permits before it is submitted to the DB executor.
4. Acquire multiple pool/resource permits in deterministic order. If all required permits cannot be acquired, release any partial acquisition and leave the node waiting.
5. Start the Spring transaction only after admission. This prevents a task from opening a transaction or holding a connection while waiting for a predecessor.
6. Release connection permits and exclusive resource ownership from transaction-completion handling, not merely when the service method returns.
7. Release success-dependent nodes only after the prerequisite physical transaction commits. On rollback, propagate failure/cancellation/retry state instead of marking the dependency satisfied.
8. A REQUIRES_NEW inner transaction is a separate physical transaction and may need an additional connection while its outer transaction is suspended. Its capacity must be included before admitting the outer execution path or isolated in a separately budgeted phase.
9. NESTED normally remains part of the same physical transaction and cannot release downstream nodes at savepoint completion.
10. Keep dependency-waiting tasks outside ThreadPoolExecutor's queue. Use the executor queue only for nodes already admitted to run.

## CAPACITY FORMULAS

For executor E:

  runnableWorkerPermits(E) <= configuredMaxThreads(E)

For connection pool P:

  schedulerConnectionLimit(P)
      = configuredMaximumPoolSize(P) - reservedConnections(P)

  sum(connectionDemand(node, P) for admitted nodes)
      <= schedulerConnectionLimit(P)

For a simple task that needs one worker and one connection from one pool:

  maximum admitted DB concurrency
      <= min(availableWorkerPermits, availableConnectionPermits)

Do not calculate concurrency as min(maxThreads, maximumPoolSize) when transactions can use multiple DataSources, REQUIRES_NEW, or more than one simultaneous physical connection. Use the per-node connectionDemandByPool map.

## CONFIGURATION PARAMETERS TO EXPOSE

```yaml
dag.scheduler.executors.<name>.coreThreads
dag.scheduler.executors.<name>.maxThreads
dag.scheduler.executors.<name>.queueCapacity
dag.scheduler.executors.<name>.rejectionPolicy
dag.scheduler.executors.<name>.keepAlive

dag.scheduler.connectionPools.<name>.maximumPoolSize
dag.scheduler.connectionPools.<name>.reservedConnections
dag.scheduler.connectionPools.<name>.admissionLimit
dag.scheduler.connectionPools.<name>.acquisitionTimeout

dag.scheduler.maxPendingTransactions
dag.scheduler.dependencyWaitTimeout
dag.scheduler.unknownAccessPolicy = REJECT | TABLE_LOCK | BYPASS_WITH_DATABASE_CONTROL
dag.scheduler.readWriteConflictPolicy
dag.scheduler.multiInstanceMode
```

maximumPoolSize should normally be read from the configured DataSource when possible. admissionLimit must not exceed maximumPoolSize - reservedConnections. If unmanaged code uses the same pool, current pool metrics and a reserve are still required because scheduler permits do not cover those callers.

## CURRENT IMPLEMENTATION BOUNDARY

The first version can safely support only operations for which the transaction manager, DataSource, transaction propagation, runtime IDs, and read/write resources are known before execution. It should reject or conservatively classify unresolved native SQL, stored procedures, dynamic predicates, and bulk DML.

The scheduler is an optimization and admission-control layer. Database constraints, isolation, locking, and rollback remain the final correctness mechanisms. A local scheduler coordinates only one JVM; multiple application instances require shared coordination to create a global DAG, or each instance must remain correct using database concurrency control.

## Primary references
https://jakarta.ee/specifications/persistence/3.2/jakarta-persistence-spec-3.2.html
https://docs.spring.io/spring-framework/reference/data-access/transaction/declarative/tx-propagation.html
https://docs.spring.io/spring-framework/reference/data-access/transaction/declarative/annotations.html
https://docs.spring.io/spring-framework/docs/current/javadoc-api/org/springframework/transaction/support/TransactionSynchronization.html
https://docs.spring.io/spring-data/jpa/reference/jpa/locking.html
https://docs.spring.io/spring-framework/docs/current/javadoc-api/org/springframework/scheduling/concurrent/ThreadPoolTaskExecutor.html
https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/util/concurrent/ThreadPoolExecutor.html
https://github.com/brettwooldridge/HikariCP
