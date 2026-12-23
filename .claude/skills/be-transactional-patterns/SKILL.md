---
name: be-transactional-patterns
description: >
  Java/Spring backend: use when defining or debugging database transaction boundaries, rollback,
  propagation, optimistic locking with Spring Data JDBC (version conflict -> 409, no retry), the
  single deadlock retry, streaming reads inside a transaction, or commit-bound events.
---

# Transactional Patterns

## Establish the boundary

- Inspect the project's Boot/Framework version, transaction manager, rollback configuration
  and caller before changing propagation. Persistence in this application is Spring Data
  JDBC (aggregate writes) plus `JdbcClient` (reads) on one `DataSourceTransactionManager`;
  there is no JPA persistence context, no lazy loading and no dirty checking — a change is
  written only when `save(...)` is called.
- Place multi-step business transactions at the application/service boundary. Preserve
  Spring Data repository transactions; repository annotations are not inherently wrong.
- Default propagation is `REQUIRED` — joins existing transaction or creates one
- **One service operation (use case) = one transaction**; it may change several aggregates;
  isolation stays PostgreSQL's `READ COMMITTED` (ADR-STACK-00005 point 14) — never set another level.
- Use `readOnly = true` for appropriate read units of work. It is an optimization hint,
  not write prevention, authorization or automatic routing to a read replica.
- Keep existing architecture and transaction-manager choices. A local database transaction
  does not make writes to another database or an HTTP provider atomic.

The snippets below are illustrative; domain classes and imports come from the application.
Snippets that are not about audit omit the audit declaration a boundary write method carries
(`be-archunit-rules`, "Audit declaration").
Adapt the [service template](templates/TransactionalOrderService.java) and compare the
[good](examples/good-transactional-service.java) and [bad](examples/bad-transactional-service.java)
examples when editing a service.

```java
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true) // default for all methods in this service
public class OrderService {

    @Transactional // overrides readOnly for writes
    @AuditDeclaration // boundary write: audited or @AuditExempt("<reason>"), ADR-STACK-00012 point 1
    public Order createOrder(CreateOrderCommand command) { // domain input, mapped from the generated ApiType…DtoGen
        inventoryService.reserve(command.items()); // participates in same TX
        return orderRepository.save(Order.from(command));
    }

    public Optional<Order> findById(Long id) {
        return orderRepository.findById(id); // readOnly = true inherited
    }
}
```

## Propagation

| Propagation | Behavior |
|-------------|----------|
| `REQUIRED` (default) | Join existing TX or create new |
| `REQUIRES_NEW` | Always create new TX, suspend existing |
| `SUPPORTS` | Join if exists, proceed without TX if not |
| `NOT_SUPPORTED` | Always run without TX |
| `MANDATORY` | Must have existing TX, throw if not |
| `NEVER` | Must NOT have TX, throw if one exists |

Participating `REQUIRED` calls use the outer transaction's isolation, timeout and read-only
settings. Catching an inner failure does not clear its rollback-only marker; outer commit
may still throw `UnexpectedRollbackException`.

`REQUIRES_NEW` needs another connection while the outer transaction retains its resources.
Account for pool capacity and lock contention. Reserve independent audit commits for the
records that must survive the operation's rollback: the `403` refusal and the audit of a read
or an export (ADR-STACK-00012 point 2). The execution audit of an operation joins the
operation's transaction, so a rolled-back operation or a preview leaves none. Do not reference
an uncommitted parent row from an independent audit transaction.

```java
// REQUIRES_NEW — the 403 refusal is audited although the operation rolls back
@Component
@RequiredArgsConstructor
class DeniedAccessAuditRecorder implements AccessDeniedAuditHook {
    private final AuditRepository auditRepository;

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordDenied(DeniedAccessEvent event) {
        auditRepository.save(AuditEntity.denied(event)); // commits independently of the operation
    }
}

// Illustrative: the execution audit joins the operation's transaction and rolls back with it.
@Transactional
@AuditDeclaration
public void approveOrder(Long id, long expectedVersion) {
    Order order = orderService.approve(id, expectedVersion);
    auditRepository.save(AuditEntity.executed("ORDER_APPROVED", order.id()));
}
```

## Self-Invocation Pitfall

```java
// BROKEN — self-invocation bypasses Spring proxy, @Transactional ignored
@Service
public class OrderService {
    @Transactional
    public void processAll(List<Long> ids) {
        ids.forEach(id -> this.processSingle(id)); // bypasses proxy!
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void processSingle(Long id) { ... } // never creates new TX
}

// FIX — extract the independently transactional operation to another bean
@Service
@RequiredArgsConstructor
public class OrderService {
    private final OrderProcessor orderProcessor; // separate bean

    @Transactional
    public void processAll(List<Long> ids) {
        ids.forEach(id -> orderProcessor.processSingle(id)); // goes through proxy
    }
}
```

## Handling Exceptions

```java
// Default: RuntimeException and Error roll back; checked exceptions do not.
// Check project-wide rollback configuration before adding per-method rules.

@Transactional(rollbackFor = InsufficientInventoryException.class) // checked exception
public Order createOrder(CreateOrderCommand command) throws InsufficientInventoryException {
    ...
}

```

Never use `noRollbackFor` or a `catch` inside the transaction to recover from an optimistic-lock
conflict (`OptimisticLockingFailureException`): the data read in this transaction is stale. Let it
roll back and leave the service; the global handler answers `409 /problems/stale-version` and the
user reloads (ADR-STACK-00004 point 10, ADR-STACK-00005 point 14). **A version conflict is never retried.**

## Optimistic Locking

Spring Data JDBC checks the `@Version` column of the aggregate root on every `save(...)`:
the `UPDATE … WHERE id = ? AND version = ?` affects no row when another transaction changed the
aggregate in between, and the repository throws `OptimisticLockingFailureException`.

```java
@Table("customer_order")
public class OrderEntity {           // persisted aggregate root (Spring Data JDBC, no JPA annotations)
    @Id private Long id;
    @Version private Long version;   // matches the version column of the table
    // ...
}

// Handles concurrent updates
@Transactional
public Order updateStatus(Long id, OrderStatus newStatus) {
    Order order = orderRepository.findById(id).orElseThrow(); // domain object, carries the version
    order.updateStatus(newStatus);
    return orderRepository.save(order); // mapped to OrderEntity; conflict surfaces HERE, at save
}
```

The domain object carries the version it was read with; the persistence mapper copies it to the
entity, so the check compares against what this unit of work actually read.

The whole aggregate (root + `@MappedCollection` children) is written and versioned together;
changes to a child entity must go through the root and its `save(...)`.

## Retrying a Deadlock — once

ADR-STACK-00005 point 14: a **deadlock** in the database is retried automatically, around the
whole transaction; a **version conflict is not retried** (above). Retrying **once** is this skill's
choice, not the ADR's. Deadlocks are prevented first by
short transactions and a deterministic lock order (e.g. sort IDs before a bulk change); the retry,
after a full rollback at the use-case boundary (outer facade), is only for an operation whose effects
are all inside the transaction (every command of ADR-STACK-00010 qualifies). Retry support ships in core Spring
Framework (`org.springframework.resilience.annotation`) — no Spring Retry dependency. Enable once
with `@EnableResilientMethods`:

```java
@Configuration
@EnableResilientMethods
public class ResilienceConfig {}

@Service
@RequiredArgsConstructor
public class OrderStatusFacade {

    private final OrderService orderService; // separate bean — retry must wrap the TX

    // PostgreSQL deadlock (SQLSTATE 40P01) is translated to a PessimisticLockingFailureException
    // subclass; OptimisticLockingFailureException is NOT included and reaches the handler as 409.
    @Retryable(includes = PessimisticLockingFailureException.class, maxRetries = 1, delay = 50)
    public Order updateStatus(Long id, OrderStatus newStatus) {
        return orderService.updateStatus(id, newStatus); // fresh @Transactional per attempt
    }
}
```

Put `@Retryable` on a method that *calls* the `@Transactional` method on another bean — each attempt
needs a fresh transaction. Retrying inside the failed transaction re-runs code in a TX already marked
rollback-only. A retrying facade must not already hold a transaction that each attempt's `REQUIRED`
method would join. Add a facade only for operations that can deadlock (several rows or aggregates
locked in varying order). A deadlock that survives the retry, and a lock wait timeout (`55P03`), end as
`409` rule-violation with the application's lock conflict code (`ProblemVocabulary.lockConflictCode`, ADR-STACK-00015
point 6): `GlobalProblemHandler` finds the SQLSTATE in the cause chain, also under Spring Data JDBC's wrapper.

## Streaming Reads Need a Transaction

PostgreSQL's JDBC driver streams a result set (instead of loading every row into memory) only
when autocommit is off — i.e. inside a transaction — **and** a fetch size is set. A query that
returns a `Stream` must therefore be consumed inside a `@Transactional` method, in
try-with-resources, and the result must be complete before the method returns:

```java
@Transactional(readOnly = true)
public ExportSummary exportOrders(LocalDate day, OrderCsvWriter writer) {
    try (Stream<OrderRow> rows = orderReadRepository.streamByDay(day)) { // fetch size set
        rows.map(OrderCsvLine::from).forEach(writer::write);                // row by row
    }
    return writer.summary(); // only the finished result leaves the transaction
}
```

- Set the fetch size once: `spring.jdbc.template.fetch-size` (used by the auto-configured
  `JdbcTemplate` behind `JdbcClient`), or on the query.
- The stream must never outlive the transaction that opened it: whoever consumes it (the
  service, or the API delegate it is passed to) runs inside that transaction, and the
  connection is released only after the try-with-resources block closes the stream.
- Query details (`JdbcClient`, keyset pagination, projections) belong to the `be-jdbc-client-reads` skill.

## Distributed Transactions (Saga Pattern)

A saga coordinates durable local steps; wrapping remote calls in `@Transactional`
does not implement one.

1. Commit the pending order, saga state and outgoing command in one local transaction.
2. Dispatch the command outside that transaction, using a stable provider idempotency key.
3. Persist each confirmed outcome and the next command atomically in another local transaction.
4. On rejection, persist failure state and a compensation command. Retry compensation
   independently, and reconcile timeouts where the remote outcome is unknown.

Do not save failure state and then throw a rollback-triggering exception from the same
transaction: that erases the state. Recovery must resume from durable state after a crash.
Use the project's existing workflow mechanism. The application has no message broker: durable
work and outgoing commands go through a job/outbox table in PostgreSQL, picked up with
`FOR UPDATE SKIP LOCKED`; each step is idempotent so a repeated pickup has no duplicate effect.

## Side Effects After Commit

For best-effort local notifications, a commit-bound listener prevents delivery on rollback.
For required delivery, persist an outbox entry with the business change or use the project's
durable publication mechanism. `AFTER_COMMIT` alone cannot recover a process crash or retry
a failed delivery.

```java
// Publisher — inside the TX
@Transactional
public Order place(Long id) {
    Order order = orderRepository.findById(id).orElseThrow();
    order.place();
    eventPublisher.publishEvent(new OrderPlaced(order.getId())); // published now; listener defers handling
    return orderRepository.save(order);
}

// Listener — runs ONLY if the TX commits successfully
@TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
public void onOrderPlaced(OrderPlaced event) {
    emailService.sendConfirmation(event.orderId()); // best effort; no durable retry
}
```

`AFTER_COMMIT` runs after the DB commits, but resources may still be bound to the completed
transaction. Delegate database writes to a separate `REQUIRES_NEW` bean. Listener failure
cannot undo the committed business write; make delivery failures observable and recoverable.
Without an active transaction the listener is skipped by default. `@Async` does not add
durable delivery.

## Verification

Test through Spring proxies and verify committed data from a new transaction. Cover checked
versus unchecked failures, inner rollback-only propagation, optimistic conflicts at commit,
audit rollback, and listener behavior after commit and rollback. Use the production database
engine for isolation and contention tests. A test-wide rollback can hide after-commit behavior.

- **Concurrent identical commands** (ADR-STACK-00011 point 3; `*IT`, PostgreSQL, the test not
  `@Transactional`; both calls released from one barrier so they overlap): exactly one is
  executed and the other ends `409`. One test for an edit guarded by `expected`; one for a create
  not declared unprotected (its protection per `be-api-contract-first`, Commands); a create
  declared unprotected is not tested. Assert the persisted state and both responses.

## Gotchas
- Agent removes repository transaction annotations - keep the unit of work and existing Spring Data behavior.
- Agent treats AFTER_COMMIT as durable messaging - use an outbox or persistent publication registry for required delivery.
- Agent uses readOnly for replica routing or write protection - neither follows from the flag alone.
- Agent commits success audit entries with REQUIRES_NEW - commit them with the business mutation (ADR-STACK-00012 point 2).
- Agent suppresses optimistic-lock rollback or retries it - let it roll back; the client gets `409`, no retry.
- Agent exempts a background write (job, takeover) from the optimistic lock (a targeted UPDATE without the version check, a second "user" version, a command that ignores a version a job moved) - every write checks and moves the version, through `save(...)` or in the same `JdbcClient` statement (ADR-STACK-00005 points 4 and 10); the client decides on the version it read and gets `409 /problems/stale-version` when the record changed in between, by a job, the API or another user.
- Agent retries a deadlock more than once or inside the failed transaction - one retry, from a separate bean, fresh transaction.
- Agent sets `isolation = SERIALIZABLE` / `REPEATABLE_READ` - `READ COMMITTED` (ADR-STACK-00005 point 14).
- Agent uses JPA idioms (`@Entity`, `EntityManager`, dirty checking, `ObjectOptimisticLockingFailureException`) - the base has no JPA; aggregates are written by Spring Data JDBC `save(...)` and conflicts raise `OptimisticLockingFailureException`.
- Agent expects a modified aggregate to be written at commit without `save(...)` - Spring Data JDBC has no dirty checking.
- Agent lets a `Stream` outlive its transaction or reads it without try-with-resources - the transaction must span the consumer; set a fetch size.
- Agent calls `@Transactional` methods on `this` — self-invocation bypasses proxy
- Agent expects checked exceptions to rollback — must add `rollbackFor`
- Agent uses `@Transactional` on `private` methods — Spring proxy can't intercept
- Agent pulls in `spring-retry` for a new Boot 4 retry path - use core `@Retryable` and `@EnableResilientMethods`; preserve existing integrations when outside the task's scope.
- Agent relies on unspecified retry/transaction advisor ordering - verify every attempt gets a fresh transaction; a separate retry facade makes the boundary explicit.

## Official sources

- [Spring transaction propagation](https://docs.spring.io/spring-framework/reference/data-access/transaction/declarative/tx-propagation.html)
- [TransactionalEventListener lifecycle](https://docs.spring.io/spring-framework/docs/current/javadoc-api/org/springframework/transaction/event/TransactionalEventListener.html)
- [Spring Data JDBC — optimistic locking](https://docs.spring.io/spring-data/relational/reference/jdbc/entity-persistence.html#jdbc.entity-persistence.optimistic-locking)

## Provenance

Adapted for this application's Java base (JDK 25, Spring Boot 4, Spring Data JDBC + `JdbcClient`, PostgreSQL 18).
Source: [rrezartprebreza/spring-boot-skills](https://github.com/rrezartprebreza/spring-boot-skills),
`skills/spring-boot-4/transactional-patterns`, MIT License, © Rrezart Prebreza.
Changes: optimistic locking with Spring Data JDBC instead of JPA/Hibernate, streaming reads inside a
transaction, outbox in PostgreSQL instead of a broker, `Long` IDs; version conflict -> `409` without
retry and one deadlock retry (ADR-STACK-00005 point 14).
