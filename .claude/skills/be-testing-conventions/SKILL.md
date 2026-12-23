---
name: be-testing-conventions
description: >
  Java/Spring backend: use when writing or reviewing tests — which test goes where, *Test
  (Surefire) vs *IT (Failsafe), the shared IT base classes AbstractIT / AbstractSchedulerIT with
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
| `*Test` | Surefire, `test` phase | plain unit tests (no Spring) and **slices with mocks** (`@WebMvcTest` + `@MockitoBean`) | JDK only — no Docker, no shared full context |
| `*IT` | Failsafe, `integration-test` + `verify` | everything that extends the shared base class (`@SpringBootTest`) and/or starts a container | Docker |

```bash
./mvnw -B clean verify        # both: *Test, then *IT (the final gate, AGENT_BEHAVIOUR-048; CI)
./mvnw -B verify -DskipITs    # *Test only (property skipITs, Failsafe)
./mvnw -B test                # *Test only
```

- Surefire includes only `**/*Test.java`, Failsafe only `**/*IT.java` (plugin setup in
  `be-maven-reactor`). A class named `…Tests` or `…ITCase` silently never runs — rename it.
- A test that starts a container or extends the shared base class is an `*IT`, whatever it tests.
- **The unit coverage gate counts only `*Test`**: JaCoCo `check-unit` needs 0.80 line coverage per package
  (`be-maven-reactor`), and an `*IT` adds nothing to it. Every new service, domain type, rule or interceptor with
  logic gets its own `*Test` with mocks in the same change, even when an `*IT` already covers the behaviour; a
  feature written with `*IT`s only fails `./mvnw -B clean verify` at `check-unit` after all its ITs went green.
- **Testcontainers needs Docker on the CI runner** (or a compatible daemon). Without it the ITs fail;
  never mark them `disabledWithoutDocker` — a silently skipped suite is green and proves nothing.

## Which test where

| What | Test | Suffix |
|---|---|---|
| domain rules, value objects, mappers, converters, the token converter | plain JUnit 5 + AssertJ, no Spring | `*Test` |
| service orchestration with collaborators hard to set up | JUnit + Mockito | `*Test` |
| security rules of one API area (filter chain, `@PreAuthorize`) | `@WebMvcTest(<Tag>ApiGenController.class)` + `@Import(<Tag>ApiDelegateImpl.class, LibSecurityConfiguration.class)` | `*Test` |
| API operation (contract, status, Problem Details, validation, authorization) | `MockMvcTester` through the generated controller, the delegate and the real service, shared context | `*IT` |
| repository, `JdbcClient` query, aggregate mapping, constraint, `search_path` | through the real repository, shared context | `*IT` |
| flow across layers incl. transactions | through HTTP or the service, shared context | `*IT` |
| real Keycloak token through the decoder | one class (`be-spring-testing-security`) | `*IT` |
| architecture | ArchUnit | `*Test` |
| migrations | Flyway CI checks (empty DB, upgrade from last release) | `*IT` |

- Choose the mix by risk, not by a fixed pyramid; transactions, locking, streaming and SQL are tested
  against the real database, never with mocks.
- **Test strength and changing existing behaviour:** every functional/non-functional requirement test
  must fail when the target behaviour is broken (never write tautological tests that only echo mock
  returns). When modifying existing behaviour rather than adding a new feature, explicitly state
  **what must remain unchanged** and include a test that fails against the previous behaviour while
  keeping the existing regression suite green.
- **PostgreSQL 18 in Testcontainers** — the image of docker-compose; never H2.
- **A performance IT** (it measures time or a query plan; name it `*LoadIT`, `*PerformanceIT`, `*StatisticsIT` or
  `*VolumeIT`) carries `@Tag("performance")`: Failsafe runs it alone after the parallel ITs (`be-maven-reactor`),
  `PerformanceTagGuardTest` checks the tag. One that compares a single duration with a limit calls
  `GarbageCollection.finishCycle()` right before the measured call: a collection that frees compiled code holds a
  request for over half a second. It counts statements from the `JdbcTemplate` log, never by `Mockito.spy`, which
  provokes such a cycle (`PerformanceTestSpyTest`). A call slow once and fast in the next identical run has no other
  plan: compare its time with `gc-it-<pid>.log` before a plan is blamed.
- **Unit test classes run concurrently** in one JVM (`be-maven-reactor`): a class that captures the process's output
  (`OutputCaptureExtension`) or attaches an appender to a shared logger is `@Isolated`
  (`ParallelUnitTestGuardTest` checks it); one that changes other global state (default time zone or locale, system
  properties) is `@Isolated` too.
- **Package:** which tests sit in the test root and which in a module's package: BACKEND-010.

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

## Requirement tags

An acceptance or integration test that verifies a documented requirement carries its ID as a JUnit 5
tag; coverage requirement → test is built from the tags. Production code carries no requirement IDs.
In a batch, a `## Criteria` row's `test` proof names the test as `Class#method`; which criteria get a
lasting test and which only the one-off `progress.py verify`: `BATCH-013`.

```java
@Test
@Tag("F-REQ-00012")   // ID of the technical specification, exactly as written there
void confirmOrder_whenAllItemsAvailable_confirmsAndReserves() { ... }
```

## Naming

`methodOrOperation_condition_expectedOutcome` — e.g. `createOrder_withoutItems_returns422`.
Test class per production class or per API tag, with the suffix of its kind: `OrderMapperTest`,
`OrdersApiIT`, `OrderRepositoryIT`, `OrdersApiSecurityTest`.

## Contract tests — every operation

- Each operation of the contract has at least one test through the generated controller: success
  status and body shape, each declared error (Problem Details `type`, `status`), validation of the
  request, and authorization rows.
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

Round trip API → database → API with boundary values: `2^31`, `2^53−1` (largest allowed ID),
the maximum of each `numeric(p,s)` column, negative values, the full number of decimal places.
A value that would lose precision must fail loudly, never be rounded.

## Architecture tests

ArchUnit rules run as `*Test` (see `be-archunit-rules`): layer direction, no JPA, `@Transactional`
only on services, generated API types only in the API layer, `@PreAuthorize` on every delegate
method, persistence types never in the API, no lossy number conversions.

## Security regression matrix

For every protected operation (technique in `be-spring-testing-security`):
- anonymous → `401`; invalid or expired token → `401`;
- authenticated without the required authority → `403`; for an operation on a record, without
  the record being loaded: a non-existent ID gets the same `403` (order of checks, ADR-STACK-00010
  point 13, `be-api-contract-first`);
- allowed caller → success, with the content asserted;
- data of another owner never appears in a response, checked with the real query;
- allowed caller whose read scope excludes an existing record → `404` (never `403`) and no record
  data, in a read and as a command target; a list neither returns nor counts it (ADR-STACK-00010 point 13);
- a reference to a record outside the read scope inside `data` or `expected` → the same answer as a
  reference to a non-existent record;
- caller who sees the record but may not perform the action on it → `403`;
- denied writes leave the database unchanged and trigger no external effect.

The read scope itself is the application's rule (its ADRs and normative design docs, or an `app-*`
supplement); these rows test it.

Exercise the real `SecurityFilterChain` and method security; do not disable filters or add a
permissive test configuration to get green tests.

## Command tests (ADR-STACK-00010)

Each command has these tests, each its own `*IT` (technique: `be-spring-testing-persistence`,
"Transactions in tests" — the test stays non-transactional; `be-transactional-patterns`,
"Verification"). "Unchanged" is asserted by reading the rows in a new transaction, never through
the test's own connection; "no external call" by the outbound client's mock having no interaction,
where the module has an outbound client (shared mocks live in the base class, see above).

- **Several targets, one fails (points 1, 2 and 4), for a command with a target list:** the whole
  command is rolled back — no target changes, no queue item is written, no external call is made;
  the answer is the failing target's `Problem` per `be-problem-details-rfc9457` (`422`/`409` name it
  in `errors[].target`; a target outside the read scope answers `404` and a forbidden action `403`,
  neither naming it, point 13).
- **Side effect after commit (point 4):** a successful command writes its queue items in the same
  transaction as its data and calls no external system before the commit; a command rolled back
  after writing them leaves no queue item.
- **Queue item processed again (point 4):** per `be-api-contract-first`, "Side effects via outbox".
- **Preview (point 7):** the command with `meta.dryRun = true` answers `applied = false`, leaves the
  rows unchanged, and returns the same `422` / `409` as the real call for the same input
  (`be-api-contract-first`, "Preview").

## Audit and history tests (ADR-STACK-00012)

- **Long-running job (point 2):** per `be-api-contract-first`, "Long-running jobs".
- **Audited operation (point 2):** per `be-spring-data-jdbc-aggregates`, "Testing".
- **Record with history (point 4):** per `be-spring-data-jdbc-aggregates`, "Testing".

## Test data

- Synthetic data only; no production copies in tests.
- Data is created by the test (or `@Sql` fixtures) and reset in `@BeforeEach`, child tables
  before parents. Reference data of lookup tables comes from the migrations.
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
- End-to-end tests against a running backend delete everything they created.

## Project-specific conventions

- Requirement tags are the IDs of the technical specification: `F-<CODE>-NNNNN` (functional, e.g.
  `F-REQ-00012`) or `N-<AREA>-NNNNN` (non-functional), five digits with leading zeros, exactly as
  written there; IDs of change requests never appear in code, tests or commits.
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
- Agent asserts only the status — also the body, the persisted state and the absence of side effects
- Agent puts requirement IDs into production code — only `@Tag` on tests
- Agent leaves an operation without a contract test — every operation, every declared error — outside a contract-only step (Contract tests)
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
Changes in this version: `*Test`/`*IT` split, shared IT base classes connected as the runtime login. Project-specific conventions: section "Project-specific conventions".
