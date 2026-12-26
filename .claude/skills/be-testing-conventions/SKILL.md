---
name: be-testing-conventions
description: >
  Java/Spring backend: use when writing or reviewing tests — which test goes where, *Test
  (Surefire) vs *IT (Failsafe), the shared web slice AbstractWebTest without a database, the shared IT
  base classes AbstractIT / AbstractSchedulerIT with
  PostgreSQL in Testcontainers, requirement tags, naming, contract tests for
  every operation, ArchUnit, number boundaries, the security matrix, command tests (rollback,
  side effects after commit, preview) and test data. Entry point; the
  be-spring-testing-* skills hold the techniques.
---

# Testing Conventions

This skill sets the conventions; the techniques are in the testing skills:
`be-spring-testing-strategy` (which test type), `be-spring-testing-fast` (context caching),
`be-spring-testing-web` (`MockMvcTester`, `RestTestClient`), `be-spring-testing-persistence`
(Spring Data JDBC, `JdbcClient`, Testcontainers), `be-spring-testing-security`,
`be-spring-testing-properties`. Where their examples differ from this skill, this skill wins
(names, base classes).

This skill describes the stack default (ADR-STACK-00006);
it applies unless an application ADR says otherwise. Application values (the range of test person
identifiers) appear here only as marked examples.

**Step 0 — load the application supplement.** Before applying this skill, list
`.agents/skills/app-*/SKILL.md` and load every one whose description names this skill. Such a
supplement (an application skill, name prefix `app-`) carries the application's values and
overrides this skill on the same point.

## `*Test` vs `*IT` — the primary split

| Suffix | Runs in | Contains | Needs |
|---|---|---|---|
| `*Test` | Surefire, `test` phase | plain unit tests (no Spring) and the **shared web slice** (`AbstractWebTest`, services replaced by mocks) | JDK only — no Docker |
| `*IT` | Failsafe, `integration-test` + `verify` | everything that extends the shared base class (`@SpringBootTest`) and/or starts a container | Docker |

```bash
./mvnw -B clean verify        # both: *Test, then every *IT, as the pull request gate (the local gate selects them: AGENT_BEHAVIOUR-048)
./mvnw -B verify -DskipITs    # *Test only (property skipITs, Failsafe)
./mvnw -B test                # *Test only
```

- Surefire includes only `**/*Test.java`, Failsafe only `**/*IT.java` (plugin setup in
  `be-maven-reactor`). A class named `…Tests` or `…ITCase` silently never runs — rename it.
- A test that starts a container or extends the shared base class is an `*IT`, whatever it tests.
- **The unit coverage gate counts only unit tests**: JaCoCo `check-unit` needs 0.80 line coverage per package
  (`be-maven-reactor`), and neither an `*IT` nor the web slice adds anything to it (ADR-STACK-00006 point 3). Every new service, domain type, rule or interceptor with
  logic gets its own `*Test` with mocks in the same change, even when an `*IT` already covers the behaviour; a
  feature written with `*IT`s only fails `./mvnw -B clean verify` at `check-unit` after all its ITs went green.
- **Testcontainers needs Docker on the CI runner** (or a compatible daemon). Without it the ITs fail;
  never mark them `disabledWithoutDocker` — a silently skipped suite is green and proves nothing.

## Which test where

| What | Test | Suffix |
|---|---|---|
| rules, calculations, state transitions, every refusal of a service | JUnit, Mockito where needed | `*Test` |
| status and shape of the answer, `400`, `422`, `401`, `403` by role, declared errors | the shared web slice, services replaced | `*Test` |
| repository, SQL branches, access scope, version condition, paging, constraints | the real repository on PostgreSQL, at every SQL statement that carries the condition | `*IT` |
| command: commit with audit and history, rollback, concurrency where it locks | service or HTTP, 1 to 3 tests per command | `*IT` |
| refusal decided by data from the database (scope `404`, version `409`, `403` on one record) | the shared rule once per rule, not per operation | `*IT` |
| the same refusal, for every command | JUnit: the command calls the rule with the right record and caller and writes nothing after a refusal | `*Test` |
| main paths of the application | HTTP through everything | `*IT` with `suite-base` |
| mappers, converters, the token converter | plain JUnit 5 + AssertJ, no Spring | `*Test` |
| real Keycloak token through the decoder | one class (`be-spring-testing-security`) | `*IT` |
| architecture | ArchUnit | `*Test` |
| migrations | Flyway CI checks (empty DB, upgrade from last release) | `*IT` |

**An `*IT` is written only for what needs the database or several layers. One that repeats a refusal already proved by a
`*Test` is not added.** The other way round a layer is too low when the test replaces what decides the result: a condition in
SQL, a constraint, a transaction, a lock, the real token or the real security (ADR-STACK-00006 point 5). The canonical module shows each layer once: `counter/service/CounterServiceTest`,
`counter/api/CounterControllerTest` (web slice), `counter/persistence/CounterRepositoryIT`, `CounterControllerIT` (the
commands as a whole). Which suite an `*IT` belongs to: "Suites and modules". An `*IT`
named in the column Doklad of a batch's §7 is a proposal: the layer follows this table.

- Transactions, locking, streaming and SQL are tested against the real database, never with mocks.
- **A test moved to a lower layer** replaces the old one only when a defect planted in the production code makes it fail.
  After areas worked in parallel are joined, plant one in every SQL condition of the module: each area may have relied on
  a test the other one removed.
- **Test strength and changing existing behaviour:** every functional/non-functional requirement test
  must fail when the target behaviour is broken (never write tautological tests that only echo mock
  returns). When modifying existing behaviour rather than adding a new feature, explicitly state
  **what must remain unchanged** and include a test that fails against the previous behaviour while
  keeping the existing regression suite green.
- **PostgreSQL 18 in Testcontainers** — the image of docker-compose; never H2.
- **A performance IT** measures time or memory and carries `@Tag("performance")` on its class, never on a method; the
  class name decides nothing (ADR-STACK-00006 point 1; `PerformanceTagGuardTest`). Failsafe runs it alone after the
  parallel ITs, and a pull request may run only chosen ones (`be-maven-reactor`), so whatever else must hold is proven
  by a class without the tag. A test that only bounds a wait (a lock, a timeout) checks behaviour, it measures nothing.
- **The number of SQL statements and the plan of a query** are checked by a class without the tag, in the parallel part
  (`PerformanceTestRulesTest` sees the helpers `StatementPlans`, `PlanReuse` and `sqlStatements`, any other form is for the review): each
  IT JVM has its own PostgreSQL and runs its classes one after another, so no other test touches the database meanwhile. A plan test states the statistics it starts from
  (`RecordedStatements.forgetStatistics`, autovacuum off; `forgetRowCounts` changes only the number of rows, so it never stands
  alone, `PerformanceTestRulesTest`) and restores them. An `ANALYZE` of tables
  emptied before states nothing: the pages earlier classes left in them decide the plan. A class that measures and also
  counts or checks a plan is split.
- **A performance IT takes its times from `MeasuredCalls`** (`@RegisterExtension`), never from a loop, a median or
  `System.nanoTime()` of its own (`PerformanceTestRulesTest`). The helper states the start (autovacuum off, no table has statistics,
  else earlier classes choose the plans; a test that needs those of its data runs `ANALYZE` after the load) and prints
  `PERF <class> <name>: …` with all samples:
  - `repeated`, a read or a preview: three first calls, each on a new connection, then the median of five calls warmed up past the
    tenth execution, where PostgreSQL decides about the kept plan. `assertWithin` takes both limits: a requirement for every call holds
    for the slowest first one too; one "after a warm-up" gives the median, and the first call has a limit of its own, from
    at least three runs on the CI runner with a reserve the class names;
  - `once`, a command or a job that cannot run twice over its data: one call for each prepared set, `assertEachWithin`; the class
    says how many sets. `samples` joins several sets, or the parts of a run a nested probe took;
  - `reported`: no limit, only the output.
- **It never uses `Mockito.spy`**: redefined classes make the next garbage collection hold the measured call for over half a
  second (`PerformanceTestRulesTest`; the helper finishes a cycle once before the first calls, not in `reported`). A call slow once and fast in the next
  identical run has no other plan: compare its time with `gc-it-<pid>.log` before a plan is blamed.
- **A bulk load** is `INSERT … SELECT` (the array methods of the module's `…TestData`), never a call per row for thousands of
  them, and analyzes a table others refer to before it fills those, else each foreign key check scans it whole.
- **A lower bound of a load test** is a number of the whole seeded volume, or 1 for a part chosen by a unit, a division or
  a handler. The seed numbers its rows itself (`row_number()`), never by the id: ids depend on the classes that ran before.
- **Before a load test is made smaller**, read `target/pg-it-<pid>.log`: the longest statement is often the seed, not the
  measured read.
- **Unit test classes run concurrently** in one JVM (`be-maven-reactor`): a class that captures the process's output
  (`OutputCaptureExtension`) or attaches an appender to a shared logger is `@Isolated`
  (`ParallelUnitTestGuardTest` checks it); one that changes other global state (default time zone or locale, system
  properties) is `@Isolated` too.
- **Package:** which tests sit in the test root and which in a module's package: BACKEND-010.

## Suites and modules

JUnit tags the build selects by; `SuiteTagGuardTest` refuses any other `suite-*` or `module-*` value. The pull request
gate runs every `*IT`, so a tag changes what runs first or locally, never what is proven.

| A new `*IT` … | Tag |
|---|---|
| belongs to its module only: the default | none, its module is its package |
| proves what most modules rest on: audit, history, access scope, locks, background jobs | `suite-common` |
| proves that the application starts, signs a caller in or runs one of its few main commands | `suite-base` |
| failed in a full run after a change of another module that the selection had left out | `module-<that module>` |

- **`suite-base`** has two minutes, the start of
  the database and Spring included; the run prints a `[WARNING]` when it takes longer (`SuiteTimeListener`), then its
  slowest class leaves. On whole classes only, in the shared context without an addition (`SpringContextCountTest`), never
  with `performance`. A new class needs a reason why the ones there do not show the defect.
- **`suite-common`** and **`module-<name>`** stand on a class or a method. A module tag is added with the fix of the test
  that was missed, never in a sweep over the code. The job summary of the red pull request names the test and the tag it lacks:
  section "Failed tests the local gate had left out" (`.github/scripts/left-out-tests.py`).
- How the build orders and selects them: `be-maven-reactor` (Tests in the build; local-verification.md).

## The shared IT base classes — one Spring context per application

Each application has one abstract base class; every `*IT` of that application extends it and adds
**nothing** that changes the context key (`be-spring-testing-fast`).

```java
// backend-service, src/test/java/app/backend/AbstractIT.java
@SpringBootTest(properties = {
    "spring.datasource.username=app_api",                              // the runtime login of db/test-admin.sql
    "spring.datasource.password=local-api-password",
    "spring.flyway.enabled=true",                                      // migrate at context start, as on LOCAL
    "spring.flyway.user=app_owner",                                    // migrations as the owner login
    "spring.flyway.password=local-owner-password",
    // OIDC variables: use the names from the project's .env.example; the prefix below is only an
    // EXAMPLE of a project prefix. Dummy values - fake tokens never reach them.
    "APP_OIDC_ISSUER_URI=http://issuer.test/realms/app",
    "APP_OIDC_JWK_SET_URI=http://issuer.test/realms/app/protocol/openid-connect/certs",
    "APP_OIDC_AUDIENCE=app-api",
    "APP_OIDC_CLIENT_ID=app-frontend",
    "app.jobs.order-cleanup.cron=-"                                    // every job off (be-scheduling-shedlock)
})
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
public abstract class AbstractIT {
}

@TestConfiguration(proxyBeanMethods = false)
class TestcontainersConfiguration {

    // Testcontainers 2: org.testcontainers.postgresql.PostgreSQLContainer; one per JVM, shared by every context
    // the deploy declaration's server command and shared memory, fsync=off (lib-db test jar); server log to a file
    private static final PostgreSQLContainer POSTGRES = PostgresServerParameters.configure(
            new PostgreSQLContainer(DockerImageName.parse(TestImages.POSTGRES))
                .withInitScript("db/test-admin.sql"))   // schemas and roles, as the one-time DB admin script creates them
        .withLogConsumer(new PostgresServerLog(Path.of("target", "pg-it.log")));

    @Bean
    PostgreSQLContainer postgres() {
        return POSTGRES;
    }

    @Bean   // only the URL: @ServiceConnection would impose the container's admin user over the logins above
    DynamicPropertyRegistrar postgresUrl(PostgreSQLContainer postgres) {
        return registry -> registry.add("spring.datasource.url", postgres::getJdbcUrl);
    }

    @Bean   // cached contexts share the server's max_connections: an unused pool shrinks to one connection
    DynamicPropertyRegistrar idlePoolLimits() {
        return registry -> {
            registry.add("spring.datasource.hikari.minimum-idle", () -> 1);
            registry.add("spring.datasource.hikari.idle-timeout", () -> 10_000);   // the shortest Hikari accepts
        };
    }
}

final class TestImages {   // the one place in test code; same references (tag@digest) as docker-compose.yml
    static final String POSTGRES = "postgres:18.7-trixie@sha256:<digest from docker-compose.yml>";
    static final String KEYCLOAK = "quay.io/keycloak/keycloak:<tag@digest from docker-compose.yml>";
    static final String KEYCLOAK_CONFIG_CLI = "adorsys/keycloak-config-cli:<tag@digest from docker-compose.yml>";
    private TestImages() { }
}
```

- `TestImages` is the only place in `backend-service` test code that names an image (`scheduler-service`:
  `AbstractSchedulerIT.POSTGRES_IMAGE`); a change of the image in `docker-compose.yml` changes it in the
  same pull request, and `TestImagesMatchComposeTest` in each module fails `verify` on a drift.
- Both services start their PostgreSQL container through the lib-db test jar (`backend/lib-db/src/test/java/app/lib/db/testing/`):
  `PostgresServerParameters.configure(container)` applies the deploy declaration's server command
  (`deploy/compose.base.yaml`) with `fsync=off` and its shared memory, and `PostgresServerLog` appends the
  container output to the file its caller names, with the JVM's pid before the extension (both services:
  `target/pg-it-<pid>.log`). A new IT setup reuses it, never the image defaults.
- `db/test-admin.sql` repeats the statements of the DB admin script (schemas, owner and runtime
  roles) with test passwords; Flyway migrates the container at context start, so ITs run against
  the real schema with the real grants and `search_path` (`db-flyway-migrations`).
- The context connects as the **runtime login** (the application's own), Flyway as the owner login.
  No `@ServiceConnection` on the database container: its connection details win over
  `spring.datasource.username`, so every IT would run as the container's superuser and prove no
  grant. `RuntimeLoginIT` guards it (`current_user` is the runtime login, not a superuser).
- A grant test (`db-flyway-migrations`, "Grants in migrations") takes plain JDBC from the context's
  `DataSource` (`dataSource.getConnection()`: the runtime login, Hikari's `schema` set, autocommit
  on, so each statement that must fail runs alone) and asserts `SQLException#getSQLState()`, never
  the message text. The reset in `@BeforeEach` runs as the same login, so it skips tables whose
  `DELETE` is revoked; tests there assert on the rows they wrote.
- **Every new `@MockitoBean`, `properties`, profile or `@DynamicPropertySource` in a subclass is a new
  context** (the PostgreSQL container stays one per JVM, `be-spring-testing-fast`). Shared mocks — e.g. the mail sender (`@MockitoBean JavaMailSender`)
  for e-mail over SMTP — and properties go into the base class; the one deliberate exception is the
  Keycloak IT (`be-spring-testing-security`), documented in that class.
- Reset data in `@BeforeEach` (child tables before parents), not by restarting the context;
  `@DirtiesContext` is not used.
- **Time in ITs:** production code reads time only through the injected `Clock` (the `clock` bean of
  `lib-core`). `TestcontainersConfiguration` adds a `@Primary` `TestClock` that wraps it, so it runs as the
  application clock (its zone included) until a test calls `testClock.setInstant(instant)` (the field of
  `AbstractIT`); `AbstractIT` calls `testClock.reset()` after each test. A test needing "today" or "now" at a
  fixed instant sets it there — never a `@TestConfiguration`/`@MockitoBean` `Clock` of its own (a new context,
  `be-spring-testing-fast`) and never `ReflectionTestUtils` on a service's `clock` field (guard: `TestClockTest`).
  A method that takes the day as a parameter is tested with a day other than the clock's (e.g. the last day of a
  period and the day after): with today everywhere, an inner read of the clock instead of the parameter stays green.
- **Background work in an IT** (a job, a queue handler) runs on a thread of its own: the test thread has request
  attributes bound (`ServletTestExecutionListener`) and the test's caller in `SecurityContextHolder`, so the work
  would get the time limits and the identity of a request, and a defect of the worker thread stays hidden.
- No `withReuse(true)` in CI; containers are cleaned up by Testcontainers at JVM exit.

**`scheduler-service`** has `AbstractSchedulerIT`: `@SpringBootTest`, **no** `@AutoConfigureMockMvc`
(it has no API). It holds one static `PostgreSQLContainer` (`POSTGRES_IMAGE`, the tag@digest of `docker-compose.yml`) started in a
static initializer that also creates the owner and runtime logins and the service's schema; a
`@DynamicPropertySource` points `spring.datasource.*` at the runtime login and `spring.flyway.user` at the
owner login (as `backend-service`), enables Flyway and sets every job cron to `-`, so no job runs unless a
test enables the sample job. `SchedulerRuntimeLoginIT` guards the login (`current_user` is the runtime
login, not a superuser) and is the grant test of the ShedLock table: `SELECT`, `INSERT`, `UPDATE` granted,
`DELETE` fails with SQLSTATE `42501`. One IT proves that the sample job runs once across two lock holders
(ShedLock table in PostgreSQL, `be-scheduling-shedlock`).

## The shared web slice — one context without a database

`AbstractWebTest` (`backend-service`, test root) starts every generated controller, delegate and structure check with the
real security configuration, method security and `GlobalProblemHandler`; every service a class of an `api` package asks
for is a mock (`WebTestConfiguration`, a new service needs no line there). A test class
`<module>/api/<Entity>ControllerTest extends AbstractWebTest` takes the mock by `@Autowired`:

```java
class CounterControllerTest extends AbstractWebTest {

    @Autowired
    CounterService counterService;   // the mock, reset after each test

    @Test
    void recordOutsideTheScope_is404() throws Exception {
        when(counterService.getDetail(any(), any())).thenThrow(new NotFoundException("Counter"));
        …
```

- A subclass adds no `@MockitoBean`, property, `@Import` or `@WebMvcTest(…)` of its own, and nobody writes a second slice:
  each would start a context (`be-spring-testing-fast`; guard `SpringContextCountTest`).
- Callers come from `TestAuthentications`; no person or account exists, so a fixed ID does.
- What the replaced service decides (a refusal by data, a rollback) is stubbed here only to prove its mapping to the
  answer; that the service refuses is proved a layer below.
- Surefire runs these classes on their own (tag `web-slice`), in one JVM one after another (`be-maven-reactor`).

## Requirement tags

A test that verifies a documented requirement carries its ID as a JUnit 5
tag, at whatever layer it is: a unit or web test that proves the requirement, or its share of it, too; coverage requirement → test is built from the tags. Production code carries no requirement IDs.
In a batch, a `## Criteria` row's `test` proof names the test as `Class#method`; which criteria get a
lasting test and which only the one-off `progress.py verify`: `BATCH-013`.

```java
@Test
@Tag("REQ-STF-001")   // ID of the requirement, exactly as written in the specification
void confirmOrder_whenAllItemsAvailable_confirmsAndReserves() { ... }
```

## Naming

`methodOrOperation_condition_expectedOutcome` — e.g. `createOrder_withoutItems_returns422`.
Test class per production class or per API tag, with the suffix of its kind: `OrderMapperTest`, `OrderServiceTest`,
`OrderControllerTest` (web slice), `OrderRepositoryIT`, `OrderControllerIT`.

## Contract tests — every operation

- Each operation of the contract has its tests in the shared web slice, without the database: success status and body
  shape, what the delegate passes to the service, each declared error (Problem Details `type`, `status`), validation of
  the request, and the `401` and `403` rows by role.
- An operation the delegate does not implement answers `501` and must fail a test, never slip through.
- Exception — a contract-only step (`BATCH-004`; a batch with `kind: contract-only`, or the first
  PR of a batch whose implementation PR follows): recognisable from its diff, which holds only the
  API model, the exported spec and their tests and adds operations answering `501`. Its new
  operations answer `501` until the implementation PR or batches (one or several, each implementing
  part of the operations); the per-operation web tests, the `501` check and the module coverage of
  `BACKEND-007` come with the implementation that implements the operation, so that after the last
  of them every operation the step added has a per-operation test. The step itself proves the model
  and the spec (`ModelRulesTest`, `SpecDocumentTest`, Spectral, the compatibility check) and may
  test what never reaches the delegate (`401` without a token, `422` on an invalid body); those
  tests stay after the implementation. A test that asserts `501` as the correct answer is never
  written.
- Serialization of numbers: IDs are JSON numbers; `BigDecimal` keeps its scale.

## Number boundary tests

Boundary values `2^31`, `2^53−1` (largest allowed ID), the maximum of each `numeric(p,s)` column, negative values, the
full number of decimal places: JSON in and out in the web slice, column in and out in the repository `*IT`.
A value that would lose precision must fail loudly, never be rounded.

## Architecture tests

ArchUnit rules run as `*Test` (see `be-archunit-rules`): layer direction, no JPA, `@Transactional`
only on services, generated API types only in the API layer, `@PreAuthorize` on every delegate
method, persistence types never in the API, no lossy number conversions.

## Security regression matrix

In the shared web slice, for every protected operation (technique in `be-spring-testing-security`):
- anonymous → `401` (an invalid or expired token: the one Keycloak `*IT`);
- authenticated without the required authority → `403`; for an operation on a record, without
  the record being loaded, so no service is called (order of checks, ADR-STACK-00010
  point 13, `be-api-contract-first`);
- allowed caller → success, with the content asserted.

Read scope, at every SQL statement that carries it, never once per rule: data of another owner is in no row, total or
count, checked with the real repository (`*IT`).

As an `*IT`, once per rule, not per operation; every command has the unit test of the row above that it calls the rule:
- allowed caller whose read scope excludes an existing record → `404` (never `403`) and no record
  data, in a read and as a command target; a list neither returns nor counts it (ADR-STACK-00010 point 13);
- a reference to a record outside the read scope inside `data` or `expected` → the same answer as a
  reference to a non-existent record;
- caller who sees the record but may not perform the action on it → `403`;
- denied writes leave the database unchanged and trigger no external effect.

The read scope itself is the application's rule (its ADRs and normative design docs, or an `app-*`
supplement); these rows test it.

Both levels exercise the real `SecurityFilterChain` and method security; do not disable filters or add a
permissive test configuration to get green tests.

## Command tests (ADR-STACK-00010)

Each command has 1 to 3 `*IT`: the commit with its audit and history, the rollback, and concurrency only where the command
locks; at least one of them goes through the whole application. Its refusals and calculations are in the unit test of the
service, the `*IT` does not repeat them. Technique: `be-spring-testing-persistence`, "Transactions in tests" (the test
stays non-transactional); `be-transactional-patterns`, "Verification". "Unchanged" is asserted by reading the rows in a new transaction, never through
the test's own connection; "no external call" by the outbound client's mock having no interaction,
where the module has an outbound client (shared mocks live in the base class, see above).

What the rollback and the commit show, and two mechanisms proved once, a command adding only its own deviation:

- **Several targets, one fails (points 1, 2 and 4), once for the shared mechanism:** the whole
  command is rolled back — no target changes, no queue item is written, no external call is made;
  the answer is the failing target's `Problem` per `be-problem-details-rfc9457` (`422`/`409` name it
  in `errors[].target`; a target outside the read scope answers `404` and a forbidden action `403`,
  neither naming it, point 13).
- **Side effect after commit (point 4):** a successful command writes its queue items in the same
  transaction as its data and calls no external system before the commit; a command rolled back
  after writing them leaves no queue item.
- **Queue item processed again (point 4):** per `be-api-contract-first`, "Side effects via outbox".
- **Preview (point 7), once for the shared mechanism:** the command with `meta.dryRun = true` answers `applied = false`, leaves the
  rows unchanged, and returns the same `422` / `409` as the real call for the same input
  (`be-api-contract-first`, "Preview").
- **A lock held elsewhere:** one wait per command and lock, the execution only (`dryRun = false`); an adaptive command above
  its scope limit. The preview is proved once, in `ConfigurationCommandLockWaitIT`.

## Audit and history tests (ADR-STACK-00012)

- **Long-running job (point 2):** per `be-api-contract-first`, "Long-running jobs".
- **Audited operation (point 2):** per `be-spring-data-jdbc-aggregates`, "Testing".
- **Record with history (point 4):** per `be-spring-data-jdbc-aggregates`, "Testing".

## Test data

- Synthetic data only; no production copies in tests.
- Data is created by the test (or `@Sql` fixtures) and reset in `@BeforeEach`, child tables
  before parents. Reference data of lookup tables comes from the migrations.
- **A class leaves the database as it found it.** `LeftRows`, registered on `AbstractIT`, compares the number of rows of
  the tables before and after each class and fails the class that left or removed some, by its name and the table. A
  command writes more than its own rows: delete its history (`*_h`) too. What nearly every class writes is removed
  after it centrally: outbound events, the accounts of callers with what hangs on them, the rows `AbstractIT` resets.
  Audit and error records are exempt, the runtime login may not delete them. It counts rows only: a changed value of a
  seeded row is the class's to restore.
- The fictitious data of LOCAL and DEV stacks (`db-flyway-migrations`) is not test data: ITs do not
  load it and do not rely on it.
- A test of rows the migrations seed asserts only columns no operation writes (codes, `created_by`,
  `created_at`), never `updated_by`, `updated_at` or `version`: every IT shares one database, Failsafe's
  class order differs between hosts, and a command IT's `@AfterEach` restores values, not stamps.
  A CI order is replayed with `-Dfailsafe.runOrder=alphabetical -Dit.test='<A>IT,<B>IT'`.
- `TestClock` does not move `now()` of the database: a history row a test inserts beside rows a command stamps with
  `now()` is dated before the real today, else it stays the latest one and decides instead of the command's row.
- A state the schema allows only after a period ends (a closed month) needs a period before the test clock's day: a
  test with closed and open periods side by side opens past ones and closes one of them.
- A caller is the account his token names: `data.account("user-" + number, person)` with `TestAuthentications` of the same
  number, or `PeopleTestData.signInName(account)`; `TestAuthentications` refuses a decision on a paired account under another name.
- A technical account is looked up by its name and its identity source or kind (`TechnicalAccountLookupTest`).
- An `UPDATE` that sets the scene of a test asserts its number of rows.
- End-to-end tests against a running backend delete everything they created.

## Project-specific conventions

- Requirement tags are the IDs of the technical specification in the form BATCH-007 names, exactly as
  written there; older tests keep the codes they carry. IDs of change requests never appear in code,
  tests or commits.
- Test persons use business identifiers (*example:* personal number) from a test range, never real
  ones. Where the repository or an application supplement fixes the range, use it; otherwise use a
  range that cannot collide with real identifiers and state it in the PR — do not stop to ask.
- Add the security-matrix rows from `be-spring-testing-security`: unpaired account and person
  without role, plus the application's own rows (*examples:* suspended person, role administration).

## Dependencies (test scope)

```xml
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-testcontainers</artifactId>
    <scope>test</scope>
</dependency>
<dependency>
    <groupId>org.testcontainers</groupId>
    <artifactId>testcontainers-postgresql</artifactId> <!-- Testcontainers 2 module name -->
    <scope>test</scope>
</dependency>
<dependency>
    <groupId>com.tngtech.archunit</groupId>
    <artifactId>archunit-junit5</artifactId>
    <scope>test</scope>
</dependency>
```

Plus the Boot 4 test starter of each technology (`spring-boot-starter-webmvc-test`,
`spring-boot-starter-security-test`, …); they are self-contained. Versions not managed by Boot go
into the parent POM (`be-maven-reactor`).

## Gotchas
- Agent applies the skill without loading the `app-` supplement that names it — Step 0 first: list `.agents/skills/app-*/SKILL.md`
- Agent stops to ask for the test range of person identifiers — use the repository's or the supplement's range, else one that cannot collide with real identifiers, stated in the PR
- Agent names a test `…Tests` or puts a container into a `*Test` — `*Test` = no Docker, `*IT` = base class/containers
- Agent uses a meta-annotation (`@AppTest`) or a bare `@SpringBootTest` on an IT — extend `AbstractIT` / `AbstractSchedulerIT`
- Agent marks ITs `disabledWithoutDocker` — CI must fail without Docker, not skip
- Agent uses H2 or an embedded database — PostgreSQL 18 in Testcontainers
- Agent uses `@MockBean` — removed in Boot 4; `@MockitoBean` / `@MockitoSpyBean`
- Agent adds `@MockitoBean`, `properties` or `@DynamicPropertySource` in an IT subclass — new context; move it to the base class
- Agent writes a second image tag next to `TestImages` — one constant per module, equal to docker-compose (`TestImagesMatchComposeTest`)
- Agent uses `@DataJpaTest` or JPA test utilities — the base has no JPA
- Agent uses `TestRestTemplate` by habit — `RestTestClient` (`@AutoConfigureRestTestClient`) or `MockMvcTester`
- Agent signs its own JWTs in tests of a resource server — fakes built by the real converter, one Keycloak IT for real tokens
- Agent builds input with `Set.of`/`Map.of` and asserts an order — it changes with every JVM, green locally and red in CI: `List.of`, `new TreeSet<>(…)`, or an assertion without order
- Agent asserts only the status — also the body, the persisted state and the absence of side effects
- Agent puts requirement IDs into production code — only `@Tag` on tests
- Agent leaves an operation without a contract test — every operation, every declared error, in the web slice — outside a contract-only step (Contract tests)
- Agent proves a `422`, a role's `403` or a service's refusal by an `*IT` — web slice or unit test (Which test where)
- Agent writes a `@WebMvcTest` of its own or a `@MockitoBean` in a web test — extend `AbstractWebTest`, take the mock by `@Autowired`
- Agent tests numbers only with small values — include the boundary values
- Agent tests a command only on success, or its rollback through the test's own transaction — the command tests, rows read in a new transaction (Command tests)
- Agent uses `org.testcontainers:postgresql` (Testcontainers 1) — Boot 4 manages `testcontainers-postgresql`

Verified by `./mvnw -B verify` in this repository: init script, URL from `DynamicPropertyRegistrar`
with the runtime login (`RuntimeLoginIT`), image with digest in `PostgreSQLContainer`.

## Provenance

Rewritten for this application's Java base (JDK 25, Spring Boot 4, contract-first API, Spring Data JDBC, PostgreSQL 18).
Source: [rrezartprebreza/spring-boot-skills](https://github.com/rrezartprebreza/spring-boot-skills),
`skills/spring-boot-4/testing-pyramid` (security regression matrix, naming, Testcontainers 2 dependencies), MIT License,
© Rrezart Prebreza (see `LICENSE.txt`). Techniques are delegated to the spring-testing-* skills from
[Kehrlann/spring-boot-testing-skills](https://github.com/Kehrlann/spring-boot-testing-skills) (Apache-2.0).
Changes in this version: `*Test`/`*IT` split, one shared web slice, each case at its lowest layer, shared IT base classes connected as the runtime login. Project-specific conventions: section "Project-specific conventions".
