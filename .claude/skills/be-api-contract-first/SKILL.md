---
name: be-api-contract-first
description: >
  Java/Spring backend: use when adding or changing a REST operation or API type - the typed API
  model in api-model, the spec exported to specs/**/openapi/** by api-spec (springdoc), number/ID/
  date/error/list conventions, openapi-generator (spring, delegatePattern) in backend-service, the
  ...ApiDelegateImpl, template customizations and the contract guards.
---

# API Contract-First

The contract is the only meeting point of frontend and backend (ADR-STACK-00003). Nobody - human or
AI - writes the OpenAPI document or the generated code. **You write the typed API model in Java;
the build exports the spec; both sides generate code from the committed spec.**

```
docs/design/backend/<area>/          contract description: operations, schemas, errors, permissions
        | the model is written from it (same PR when behaviour changes)
        v
backend/api-model                    Java records, enums, endpoint interfaces - the source of truth
        | ./mvnw clean verify: api-spec starts a small app, springdoc serves the groups, the build saves them
        v
specs/<app>/openapi/public/<area>/<module>-service-public.json     committed; the commit is its version
        |                                         |
        v                                         v
backend-service: generated ...ApiGen,               frontend: generated TypeScript (ApiType..., ...Api)
...ApiGenController, ...ApiGenDelegate, ApiType...DtoGen in target/ (not committed)
        |
        v
...ApiDelegateImpl (hand-written, module's api package)
```

**The backend implements the generated delegate interfaces, never the model interfaces**
(ADR-STACK-00003): the spec is the contract and both sides read it the same way.

## 1. What you may touch

| Artifact | Who writes it |
|---|---|
| `backend/api-model/**` | you (the only API source) |
| `docs/design/backend/<area>/` contract description | you, in the same PR as a behaviour change |
| `specs/**` | the build only - commit what it produced, never edit |
| `backend-service/target/generated-sources/**` | the generator only - never edit, never commit |
| `backend/openapi-generator.json`, `backend/openapi-templates-customization/**`, `backend/openapi-templates-original/**` | controlled change only ([template-customizations.md](template-customizations.md); a type mapping as `docs/design/` decides it), never slipped into a feature change; the `be` side edits it and logs a PC row (PC-001), no request |

An API change follows the "API change" steps (ADR-STACK-00003, point 8): description -> model ->
regenerated spec -> backend (and later frontend) compile again. Agreement between code and
description is confirmed by the reviewer of the change, never by a tool comparing spec and
description. The full file list for adding a field (description, model, spec, migration, domain,
entity, row, mappers, tests) is the "Adding a field" checklist in `be-backend-layers`.

`docs/design/backend/` (areas, approved `x-` extensions) may not exist yet in a new repository.
Then: one area `main`, no `x-` extensions at all, and the contract description goes into the pull
request text until the folder is created.

## 2. Writing the API model (`api-model`, package `app.api..`)

- **Naming (`ApiType` prefix, ADR-STACK-00013 points 1–3):**
  - Every type exported as a schema or inlined into an operation carries the **`ApiType`** prefix: records (request, response, shared), enums (`@Schema(enumAsRef = true)`), sealed/`@JsonSubTypes` subtype-family interfaces, named generic classes, and nested types.
  - Design documents name concepts; in Java and OpenAPI they become `ApiType` + concept (e.g., `CommandResult` → `ApiTypeCommandResult`, `CounterStatus` → `ApiTypeCounterStatus`).
  - **Exemptions (no `ApiType`):** operation `*Endpoint` interfaces (`CountersEndpoint`, `UsersEndpoint`), constant catalogs, and the root package `app.api` (annotations such as `@ApiSpec`, `NotImplementedException`, export helpers only — never records, enums, or plain interfaces).
  - **Schema name = simple class name**, unique across the entire `api-model` module. Never override it with `@Schema(name = ...)` or rename it in `SpecExportConfiguration`; any library type (such as `ProblemDetail`) must be replaced by an `ApiType…` model type rather than exported directly.
- **Records** for request/response types, **enums** for system enumerations, **endpoint
  interfaces** with Spring MVC mapping annotations (`@RequestMapping`, `@PostMapping` for domain reads
  and commands; `@GetMapping` only on the `/api/users/me` status-endpoint exception and approved download
  transfer endpoints) plus Swagger annotations (`@Tag`, `@Operation`, `@ApiResponses`, `@Schema`,
  `@ArraySchema`). No logic: interface methods are `default` and throw `app.api.NotImplementedException`.
- Every endpoint interface carries `@ApiSpec(area = "main", visibility = PUBLIC, module = "backend")`
  - it decides which spec file the operations land in: `area` = an area name from the list in
  `docs/design/backend/` ("main" is the example used throughout this skill), `visibility` =
  who may call it (ADR-STACK-00003 point 3: `PUBLIC` = public interface, `SERVER` = reachable inside the
  internal infrastructure, `INTERNAL` = within one application only; *example:* an application
  whose only API is the main backend's uses `PUBLIC` alone), `module` = the application without
  `-service`. Templates: `templates/ApiSpec.java` (annotation, exception, example interfaces).
- `operationId`: readable camelCase `<verb><SingularResource>` (`searchProjects`, `getProject`,
  `getProjectSummaryView`, `approveProject`); it becomes the generated method name. Each operation
  carries **exactly one `@Tag`**, and the tag name **must not contain `Api`** (case-insensitive)
  because the generator appends `ApiGen`
  (`@Tag(name = "Users")` → `UsersApiGen`, `UsersApiGenController`, `UsersApiGenDelegate`).
- Names in the contract are English; JSON fields `camelCase`; paths under `/api/`, plural nouns,
  `kebab-case`, nesting at most two levels; codes of enums, reasons and errors `UPPER_SNAKE_CASE`
  (ADR-STACK-00004, point 7). **No version segment in paths** (ADR-STACK-00004, point 12): `/api/users/me`.
- No marker extensions for traceability (`x-des-id` and similar are rejected, ADR-STACK-00003). Any `x-`
  extension only from the approved list in `docs/design/`.

- **Descriptions (API-001):** every `ApiType…` type, field, enum, operation, parameter, response and tag carries an English
  description, written once, with the element, in its annotation (`@Schema(description)`,
  `@Operation(summary, description)`, `@Parameter(description)`, `@ApiResponse(description)`,
  `@Tag(name, description)`); a property that is a bare `$ref` is exempt. The meaning of a field lives in the
  Czech chapter of `docs/`; a change of a field's row there changes its description in the same PR.
  `backend/api-spec/src/test/java/app/apispec/SpecDocumentTest.java` rejects any element without one.
  `field.py --description` writes them for a new field (`/new-module`).
- **Constraints the export cannot carry** (`@Digits` scale, `@Null` target, uniqueness in lists, `expected` ↔ `target`) are
  checked by hand in the API layer; the model keeps such an annotation only next to that check.

### Types (ADR-STACK-00004, points 1-5, 8)

| Value (by its range in the data model) | Java in the model | OpenAPI | Generated Java |
|---|---|---|---|
| technical ID (DB `bigint` <= 2^53-1) | `Long` | `integer`, `int64`, `maximum: 9007199254740991` | `Long` |
| small integer | `Integer` | `integer`, `int32` | `Integer` |
| exact decimal (money, effort in MD), integer above 2^53-1 | `BigDecimal` (`BigInteger` for the latter) | `number`, `format: decimal` | `BigDecimal` |
| measured value without exactness claim | `Double` | `number`, `double` | `Double` |
| date | `LocalDate` | `string`, `date` (`YYYY-MM-DD`) | `LocalDate` |
| instant | `Instant` | `string`, `date-time` (UTC, `Z`) | `OffsetDateTime` (`Instant` <-> `OffsetDateTime` in `CommonMappings`, `be-mapstruct-dto-layers`) |
| month (`YYYY-MM`) | as `docs/design/` decides (e.g. `YearMonth`) | `string` with the format `docs/design/` decides | the type `backend/openapi-generator.json` maps it to |

- **Numbers are never strings**, IDs are numbers: no `typeMappings` or custom mappings for numbers.
  `float` nowhere. Other `typeMappings` only as [template-customizations.md](template-customizations.md)
  lists them or the application's contract description in `docs/design/` decides them; the month
  `YYYY-MM` encoding is decided there - read it, ask only when it is missing.
- Required fields are `required`; a field the model allows empty is `nullable: true` and carries
  `null`. An omitted field never stands for `null`. How to write each case in the record
  (`@NotNull`, `@Schema(requiredMode = REQUIRED, nullable = true)`, `@Nullable`), length limits
  (`@Size(max = n)` → `maxLength` → `422`) and which changes need the `api-breaking` label:
  [fields.md](fields.md).
- Every list is written `@ArraySchema(arraySchema = @Schema(description = …), schema = @Schema(implementation =
  <item type>.class))`, never with a plain `@Schema` (guard: `be-archunit-rules`, rules over the API model module).
- A nullable list carries `nullable` on the array, never on its items: `@ArraySchema(arraySchema = @Schema(nullable
  = true, description = …), schema = @Schema(implementation = …)) @Nullable List<@Valid …>` (`docs/design/backend/api-schemas/common.md`, Seznam `required`
  + `nullable`). No component schema is `nullable` (the export strips it; null belongs to a use). Guard: `SpecDocumentTest.itemsAndComponentsNeverNullable`.
- Every field has a concrete type. A free-form object or untyped map only with a reason written in
  the contract description. Lists always declare their item type.
- System enumerations are enums in the contract (`ApiType*` with `@Schema(enumAsRef = true)`); administrator-managed code
  lists are resources with `id`, `code`, `name`, not enums. Adding an enum value is compatible;
  removing or renaming is breaking. Classify every value set (*fixed enum* / *managed lookup table*
  / *constrained free text*) and keep its values, and every length or range limit, equal in the DB,
  the `api-model`, the domain and the frontend translations.
- Polymorphism only for a closed family of subtypes of one domain concept ("is a kind of"): `oneOf`
  with a `discriminator` and a complete `mapping`, every subtype a named `ApiType…` schema (ADR-STACK-00010,
  point 8). `mapping` keys are subtype codes declared in the model in `UPPER_SNAKE_CASE` — never
  schema or class names, so `ApiType` never leaks into JSON payloads (external-standard code
  exceptions live in `backend/api-spec/spectral-exceptions.json` with a mandatory `reason`, and still
  never permit a class or schema name; ADR-STACK-00013 point 2). A general "data pipe" of unrelated
  types, `anyOf`, and a free object are not allowed. Adding a subtype to a family returned in a
  response is a breaking change (`api-breaking`).
  - **Declaring a subtype family in `api-model` (`ModelRulesTest` enforces all annotations 1:1):**
    ```java
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @JsonSubTypes({
        @JsonSubTypes.Type(value = ApiTypeGeometryPoint.class, name = "POINT"),
        @JsonSubTypes.Type(value = ApiTypeGeometryPolygon.class, name = "POLYGON")
    })
    @Schema(
            oneOf = {ApiTypeGeometryPoint.class, ApiTypeGeometryPolygon.class},
            discriminatorProperty = "kind",
            discriminatorMapping = {
                @DiscriminatorMapping(value = "POINT", schema = ApiTypeGeometryPoint.class),
                @DiscriminatorMapping(value = "POLYGON", schema = ApiTypeGeometryPolygon.class)
            })
    public sealed interface ApiTypeGeometry permits ApiTypeGeometryPoint, ApiTypeGeometryPolygon {}
    ```
  - **Migrating a legacy family (ADR-STACK-00013 point 7, ADR-STACK-00004 point 12):** if an existing
    family derived discriminator values from class/schema names, move its discriminator values to explicit
    `UPPER_SNAKE_CASE` codes in a separate two-step change first (add new codes, switch callers, remove
    old values later), and only then rename any schema or class.

### Operations, commands, reads, preview, jobs and errors (ADR-STACK-00010, ADR-STACK-00011)

An application may name shared concept types (`RequestMeta`, `CommandMeta`, `EntityRef`, `CommandResult`,
`JobRef`, `JobStatus`, `Problem`, `Violation`) in `docs/design/`; in Java `api-model` and the exported
OpenAPI spec every shared or module type carries the `ApiType` prefix (`ApiTypeCommandResult`,
`ApiTypeRequestMeta`, …, ADR-STACK-00013). `fields.md` (no `PUT`/`PATCH`/`DELETE` for domain data)
always applies.

- **Commands (`POST /api/<plural>/<verb-phrase>`, ADR-STACK-00010 pts 1–3, 6; ADR-STACK-00011 pts 2–3):**
  - Every user action confirmed at once is **one command call = one `@Service` `@Transactional`
    operation** covering 1..N targets and all affected aggregates: whole command commits or rolls back
    together (no partial results; per-item isolation only via async job).
  - Body shape composed by fields (never inheritance): `{ meta: ApiTypeCommandMeta, expected:
    List<ApiTypeEntityRef>, target, data }`.
    - `meta`: `requestId` (`string`/`uuid`, optional in model) and `dryRun` (`boolean`), plus only
      cross-cutting fields approved in `docs/design/`.
    - `expected`: `ApiTypeEntityRef` `{ kind, id, version }` for every existing record modified or
      relied upon (`[]` only for a parentless create; parent ref + version when creating under a
      parent). Backend checks all `expected` versions up front before mutating; every stale record
      triggers `409 stale-version` with all stale refs listed in `errors[].target`.
    - `target`: named target type or 1..N target list carrying per-item record ref and per-item
      values (an ID appears once in `target`, never duplicated in `data`).
    - `data`: common command data (`@Valid`, field obligations per command schema). A command with
      no common data sends `data: ApiTypeNoData` (Spectral `api-command-operation-shape` requires all
      four parts); a create without a target sends `target: []`
      (`ApiTypeCounterRemoveCommand`, `ApiTypeCounterCreateCommand`).
  - Shared response: **`ApiTypeCommandResult`** `{ applied, affected[] ({ ref: ApiTypeEntityRef with
    new version, change: ApiTypeChangeKind }), warnings[]: ApiTypeViolation, requestId }`. The client
    refreshes full entity state via a read call.
  - Duplicate protection is stateless (never store/replay by `requestId`): edits/deletes rely on
    `expected` versions (`409` or `404`); creates rely on DB uniqueness (`409`), parent `expected`
    version, or an explicit contract note when unprotected (guarded on FE by double-click lock).

- **Reads (`POST …/get`, `POST …/search`, ADR-STACK-00010 pt 5; ADR-STACK-00004 pt 11; ADR-STACK-00005 pt 18):**
  - Closed domain read verbs: `POST /api/<plural>/get` (record detail, server view, form
    calculation) and `POST /api/<plural>/search` (paged list). Never `@GetMapping` or entity-style
    names like `list…` for domain data.
  - All inputs — record ID, filter, multi-field sort (last key always ID), paging (`page`, `pageSize`
    default `50`, max `500`; page numbering base decided in `docs/design/`) — travel in the request
    body alongside `meta: ApiTypeRequestMeta`, keeping search terms and human identifiers out of URLs
    and logs.
  - Filter, caller's row-level read scope, sort, paging, `total`, and optional `totals` are computed
    together in the SQL query (`total`/`totals` count only rows within the caller's read scope).

- **Technical and transfer endpoints outside reads/commands (ADR-STACK-00010):**
  - Only the status endpoint (`GET /api/users/me`), health probes, browser push (SSE), file
    downloads (`GET …/{jobId}/file`, authenticated strictly via `Authorization: Bearer` header — no
    tokens/secrets in URLs — returning `404` when outside read scope), and `multipart/form-data`
    uploads (`command` JSON part carrying `{ meta, expected, target, data }` + `file` part) may step
    outside the `POST …/get|search|<verb-phrase>` shape, tracked in `docs/design/` and registered
    with a reason in `backend/api-spec/spectral-exceptions.json`.

- **Preview (`meta.dryRun`, ADR-STACK-00010 pt 7):**
  - Calls the exact same command endpoint with `meta.dryRun = true`: executes the same validation,
    authorization, and business-rule path inside a transaction rolled back at the end, returning
    `ApiTypeCommandResult` with `applied = false`, predicted `affected[]`, and `warnings[]` (and same
    `422`/`409` on violations). Never add separate `.../preview` endpoints (only saved preview runs need
    their own entity).

- **Long-running jobs (`ApiTypeJobRef`, `ApiTypeJobStatus`, ADR-STACK-00010 pt 12):**
  - Commands exceeding the application's sync threshold create a job row in the same transaction and
    return `ApiTypeJobRef`. Shared `ApiTypeJobStatus` (polled via `POST …/get`) reports status,
    progress, timestamps, terminal `ApiTypeCommandResult` or `ApiTypeProblem`, result ref, and
    `expiresAt`. Contract doc fixes single-transaction vs per-item failure isolation; result files
    download via `GET …/file` (`Authorization: Bearer`).
  - Audit (ADR-STACK-00012 point 2): the command that starts a job writes the audit record of its
    creation in the command's transaction; the job's end writes a second record with its outcome —
    done, or failed with the error code.
  - **Test:** both records, for a successful and for a failed run (the failed record carries the
    error code). Who is the actor and which jobs are audited beyond the minimum: the application's
    supplement, which extends this test.

- **Order of checks (`ADR-STACK-00010` pt 13):**
  1. Operation permission independent of records → `403` (`/problems/operation-not-permitted`)
     **without loading database rows**;
  2. Read scope of targets and refs in `expected`/`data` (subject to shared ref rules in
     `docs/design/`) → `404` (`/problems/not-found`) for anything missing or outside read scope;
  3. `expected` versions (all checked up front) → `409` (`/problems/stale-version`);
  4. Action permission on the visible record → `403` (every `403` audited in its own transaction,
     including during preview);
  5. Record state and business rules → `422` / `409`.

- **Side effects via outbox (`ADR-STACK-00010` pt 4):**
  - Never call external systems inside the command transaction. Enqueue emails, webhooks, and outbound
    events into an outbox table in the **same transaction**, and process after commit with
    at-least-once delivery and a stable item ID for recipient deduplication (storing status, attempts,
    last error code without payload values; log `ERROR` once at boundary when retries exhaust).
  - **Test (ADR-STACK-00010, "Testy backendu"):** an item whose processing failed after pickup and
    is processed again goes out with the same item ID.

- **Request identity `meta.requestId` (`ADR-STACK-00011` pts 1, 4, 6, 8):**
  - Every command (`ApiTypeCommandMeta`) and read (`ApiTypeRequestMeta`) body carries optional
    `requestId` (`String` with `@Schema(format = "uuid")`, never `UUID` — `ModelRulesTest` rejects
    `UUID.class` and ADR-STACK-00011 pt 1 forbids turning an invalid value into HTTP 400). Shared clients
    send it always (once per user confirmation on commands, per call on reads; reused only on
    automatic HTTP retry). Missing or invalid values never fail validation — the backend generates a
    UUID at ingress and propagates it to logs, audit, history, outbox, jobs, `ApiTypeCommandResult`,
    and `ApiTypeProblem`.

- **Error responses, concurrency and problem declarations (`2026-11-19-contract-error-responses.md`, `ADR-STACK-00004` pts 9–10, 14):**
  - Every operation declares all status codes it can return via `@ApiResponses`: error responses use
    `application/problem+json` referencing one shared **`ApiTypeProblem`** schema (`type = /problems/<code>`,
    `traceId` matching `X-Correlation-Id`, `requestId`, optional `reason` on `no-access`, and
    `errors[]` of **`ApiTypeViolation`** `{ code, field, target, params, message }` — never a
    separate `ValidationProblem` type). `401` declares an empty body (omit `@Content`).
  - `422` field/input errors; `400` unreadable body (or invalid path/query type on technical/transfer
    endpoints); `403` split between `/problems/no-access` (`reason`: `UNPAIRED`, `NO_ROLE`, …) and
    action/operation `/problems/operation-not-permitted`; `404` missing or
    outside read scope; `409` distinct `stale-version` (versions travel in body, never `ETag`/`If-Match`,
    no retry) vs business `rule-violation`. No submitted values, SQL, or exception class names in error
    messages. No `423`, no `429`. Mechanics: `be-problem-details-rfc9457`.

## 3. Exporting the spec (`api-spec`)

The spec is generated at build by **starting a small application that contains only the API
model** and reading the documents from springdoc (ADR-STACK-00003, point 2). Templates:
`templates/api-spec-pom.xml`, `templates/SpecExportConfiguration.java`,
`templates/ApiSpecApplication.java` (main class and a stub controller).

- `api-spec` = `api-model` + `spring-boot-starter-webmvc` + springdoc. No database, no libraries,
  no application beans. It holds one stub `@RestController` per endpoint interface (no logic; the
  inherited `default` methods are enough for springdoc) and the main class
  `app.apispec.ApiSpecApplication`.
- **One springdoc group per spec file**: group `<visibility>-<area>-<module>`, filtered by the
  `@ApiSpec` of the declaring interface.
- **Type customizers** (a property customizer and a parameter customizer, incl. collection items)
  write the standard types of the table above: `Long` -> `int64` with the maximum,
  `BigDecimal`/`BigInteger` -> `number`/`decimal`. They add no `x-java-type` or other extensions.
- **Jackson 2 exception:** swagger-core resolves types with Jackson 2, so `api-spec` (and only
  `api-spec`) has Jackson 2 on its classpath. Every other module uses Jackson 3 only
  (`be-maven-reactor`).
- **No schema renaming on export:** `SpecExportConfiguration` never renames schemas — each schema
  keeps its `ApiType…` simple class name (`SpecDocumentTest` checks that `components.schemas` is a
  subset of non-root `app.api..` simple class names).
- **Determinism** (the CI freshness check depends on it): in `application.yml` set
  `springdoc.api-docs.version: openapi_3_0`, `springdoc.writer-with-order-by-keys: true`,
  `springdoc.writer-with-default-pretty-printer: true`; a global customizer forces
  `openapi: 3.0.3` and fixed `servers`. No timestamps, no build-machine URLs.
- **Build** (Maven, in `api-spec`): `build-helper-maven-plugin:reserve-network-port` first in
  `pre-integration-test` (reserves dynamic ephemeral `api-spec.port` and `api-spec.jmxPort` right before the start,
  `/be-spring-boot-layers`; never define them in static
  `<properties>` — Maven would resolve them before the plugin runs; version from the Boot parent),
  `spring-boot-maven-plugin:start` in
  `pre-integration-test`, `springdoc-openapi-maven-plugin:generate` in `integration-test` - one
  execution per spec file, `apiDocsUrl` `.../v3/api-docs/<group>`, `outputDir`
  `${repo.root}/specs/<app>/openapi/<visibility>/<area>`, `outputFileName`
  `<module>-service-<visibility>.json` - and `stop` in `post-integration-test`.
- Consequence: the export runs in `verify` (also with `-DskipITs`), not in `compile`/`package`.
  When a spec file disappears (area removed), delete it in the same PR.
- File naming: the backend's public spec of area `main` is
  `specs/<app>/openapi/public/main/backend-service-public.json`.
- Switching an existing repository from an earlier export or generator mode:
  [template-customizations.md](template-customizations.md), "Switching".

Verified in the stack's reference implementation (springdoc 3 with the forced `3.0.3`, start/stop
with Spring Boot 4.1, dynamic ports).

## 4. Generating the backend code (`backend-service`)

openapi-generator `spring` (ADR-STACK-00001, point 5) with the **delegate pattern** - the generator mode
this skill set uses; the ADRs fix only the generator and that its configuration and templates
change under control (ADR-STACK-00003, point 6). Configuration: `backend/openapi-generator.json`
(`templates/openapi-generator.json`), the version in the parent POM, plugin settings and executions in
`backend-service` (`templates/backend-service-openapi-fragment.xml`).

| Setting | Value | Why |
|---|---|---|
| `generatorName` | `spring` | |
| `delegatePattern` | `true` | hand-written code only in the delegate |
| `interfaceOnly` / `skipDefaultInterface` | `false` / `false` | controller + delegate are generated; with `skipDefaultInterface=true` the delegate pattern stops compiling |
| `useSpringBoot4`, `useJackson3` | `true` | Boot 4, `tools.jackson` |
| `useBeanValidation` | `true` | constraints from the spec |
| `openApiNullable` | `false` | nullability by `nullable: true`, no `JsonNullable` |
| `modelNameSuffix` | `DtoGen` | `ApiTypeProjectDtoGen` never clashes with domain `Project` and marks generated models (`ADR-STACK-00013`) |
| `apiNameSuffix` | `ApiGen` | `UsersApiGen`, `UsersApiGenController`, `UsersApiGenDelegate` (requires tags without `Api`) |
| `hideGenerationTimestamp` | `true` | deterministic output |
| `skipValidateSpec` | `false` | spec validation is never switched off (ADR-STACK-00003) |
| `skipIfSpecIsUnchanged` | `true` | an unchanged spec regenerates nothing, so nothing recompiles; when `clean` is needed: `be-maven-reactor` section 9 |
| supporting files | `ApiUtil.java` only | full supporting files add a second `@SpringBootApplication` |
| `templateDirectory` | `backend/openapi-templates-customization/JavaSpring` | [template-customizations.md](template-customizations.md) |
| `useOneOfInterfaces` | `true` | `oneOf` families become interfaces |
| `containerDefaultToNull` | `true` | a nullable list stays `null`, never an empty list |
| `additionalItemsAnnotations` | `@NotNull` | list items are `List<@NotNull …>`: a `null` item is a 422 `REQUIRED` (the generator drops it for `nullable` items, which the export never writes) |

- **`year-month`** properties are generated as `java.time.YearMonth`.
- **Required + nullable property:** no `@NotNull` (null is a valid value); a missing key is a 422 `REQUIRED` via
  `@RequiredKeys` (lib-web `app.lib.web.validation`), generated by the customized `pojo.mustache`
  (presence tracking, [template-customizations.md](template-customizations.md)).

- **Placement (`ADR-STACK-00013` points 4–5):**
  - **Variant 1 (default — single implementing service):** generated server code lives in
    `app.backend.api.generated.<area>` (+ `.model`) under `backend/backend-service/target/generated-sources/`,
    never committed (ADR-STACK-00003, point 5), and picked up by `@SpringBootApplication` component scan.
  - **Variant 2 (multiple services implementing the same server code):** only when more than one
    service implements the **same** generated server code (using Variant 2 without that scenario is a
    review finding). Code moves to a shared library under `app.generated.<area>` (non-nested spec
    packages with `.model` as the only subpackage), explicitly registered on a separate
    `@Configuration` class (never on `@SpringBootApplication`) via an anchor class scan. The exact
    anchor class shape and template customizations for Variant 2 are not decided yet — a batch
    meeting that scenario MUST stop and ask for a template change.
  - **Calling service (`ADR-STACK-00013` point 5):** a service that only calls another service's API
    generates its own client or models (`*DtoGen`) in its own per-spec package — it never depends on
    a Variant 2 server library (whose controllers/delegates would expose `501` endpoints).
- Tolerating unknown enum values on input (ADR-STACK-00004, point 6) needs a generator setting: open
  (decided by the architecture owner in `docs/design/`); until then do not add one on your own.

## 5. Implementing the delegate

The generated `...ApiGenController` calls the `...ApiGenDelegate`. Its implementation is the **API
adapter**: map `ApiType...DtoGen` <-> domain with a MapStruct mapper, call **one** service method, wrap the
result in `ResponseEntity`. No business logic, no `@Transactional`, no repositories here.

Domain module example — one read (`POST .../search`) and one command (`POST .../approve`) on `ProjectsApiGenDelegate`:

```java
package app.backend.project.api;

import app.backend.api.generated.main.ProjectsApiGenDelegate;
import app.backend.api.generated.main.model.ApiTypeApproveProjectCommandDtoGen;
import app.backend.api.generated.main.model.ApiTypeCommandResultDtoGen;
import app.backend.api.generated.main.model.ApiTypeProjectSearchRequestDtoGen;
import app.backend.api.generated.main.model.ApiTypeProjectSearchResultDtoGen;
import app.backend.project.service.ProjectService;
import app.lib.security.AppAuthentication;
import app.lib.security.Roles;
// lombok, ResponseEntity, PreAuthorize, Component imports omitted

@Component
@RequiredArgsConstructor
public class ProjectsApiDelegateImpl implements ProjectsApiGenDelegate {

    private final ProjectService projectService;
    private final ProjectApiMapper mapper;

    @Override
    @PreAuthorize(Roles.HAS_USER)
    public ResponseEntity<ApiTypeProjectSearchResultDtoGen> searchProjects(ApiTypeProjectSearchRequestDtoGen body) {
        var page = projectService.search(mapper.toQuery(body), AppAuthentication.current());
        return ResponseEntity.ok(mapper.toSearchDto(page));
    }

    @Override
    @PreAuthorize(Roles.HAS_ADMIN)
    public ResponseEntity<ApiTypeCommandResultDtoGen> approveProject(ApiTypeApproveProjectCommandDtoGen body) {
        var result = projectService.approve(mapper.toCommand(body), AppAuthentication.current());
        return ResponseEntity.ok(mapper.toResultDto(result));
    }
}
```

Status-endpoint exception (`GET /api/users/me`):

```java
package app.backend.user.api;

import app.backend.api.generated.main.UsersApiGenDelegate;
import app.backend.api.generated.main.model.ApiTypeUserResponseDtoGen;
import app.backend.user.service.UserAccessService;
import app.lib.security.AppAuthentication;
import app.lib.security.Roles;
// lombok, CacheControl, ResponseEntity, PreAuthorize, Component imports omitted

@Component
@RequiredArgsConstructor
public class UsersApiDelegateImpl implements UsersApiGenDelegate {

    private final UserAccessService userAccessService;
    private final UserApiMapper mapper;

    @Override
    @PreAuthorize(Roles.HAS_ENTRY)
    public ResponseEntity<ApiTypeUserResponseDtoGen> getMe() {
        var profile = userAccessService.loadProfile(AppAuthentication.current());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(mapper.toDto(profile));
    }
}
```

- Hand-written delegate implementations keep the `...ApiDelegateImpl` name without `Gen` (only
  generated code carries `DtoGen`/`ApiGen`; ArchUnit relies on `*ApiDelegateImpl` to enforce
  `@PreAuthorize`). The `...Impl` name is allowed because the interface is generated (ADR-STACK-00001,
  point 7: a service interface exists only when a tool generates it, at a module or external-system
  boundary, or when there are several implementations; otherwise a concrete class).
- Every public delegate method carries `@PreAuthorize` with a role constant
  (`be-oauth2-resource-server`); ArchUnit checks it (`be-archunit-rules`).
- Every operation the delegate does not override answers `501 Not Implemented`; if the delegate
  bean is not picked up, **every** operation answers 501. A web test per operation catches both —
  except in a contract-only step until its implementation (`be-testing-conventions`, Contract
  tests).
- The delegate lives in the module's api package (`app.backend.<module>.api`), so the
  application's component scan finds it. Never write a `@RestController` of your own.

## 6. Guards

Freshness check of `specs/`, Spectral lint, round-trip compilation, `ModelRulesTest`, `SpecDocumentTest`,
ArchUnit over backend, `oasdiff` + `removed_schemas` compatibility (renaming any `ApiType*` schema is
a breaking change requiring the `api-breaking` label, ADR-STACK-00013 point 7), and locked generator
config — table and open points in [guards.md](guards.md). All green in `./mvnw -B -ntp clean verify` and
`backend/scripts/api-guards.sh` (API-005).

A new optional field of a request changes its sample bodies too, it is sent as `null`: update the serialization test in the
same change and write the `requests/fe/` file at once.

A new value of an enum with labels on both sides: a backend test may compare them with a frontend file
(`git grep -l 'repoPath("frontend' -- backend`). It compares only what both sides name; completeness is kept by the type check of
the frontend.

## 7. Generator template customizations

Controlled changes of the generator templates (`generatedAnnotation.mustache`, `pojo.mustache`
with Lombok constructors on generated DTOs) and the upgrade procedure:
[template-customizations.md](template-customizations.md).

## Gotchas

- Agent edits `specs/**` or generated sources - change the model and rebuild
- Agent makes `backend-service` implement the `api-model` interfaces - implement the generated `...ApiGenDelegate`
- Agent uses `ApiType` outside `api-model` and generated code (`ApiType*DtoGen` on BE, `ApiType*` on FE), or puts `DtoGen`/`ApiGen` on hand-written classes - domain/row/entity/service/mapper names never carry `ApiType` or `Gen`
- Agent renames a schema via `@Schema(name = ...)` or in `SpecExportConfiguration` - schema name must equal the `ApiType*` simple class name
- Agent omits `@Tag`, puts multiple tags, or includes `Api` in a tag name - every operation needs exactly one tag without `Api`
- Agent chooses Variant 2 (`app.generated`) without multiple implementing services, or invents a Variant 2 anchor shape - Variant 1 is default; stop and ask for a template change
- Agent renames an `ApiType*` schema without `api-breaking` - schema renames are breaking changes (`ADR-STACK-00013` point 7)
- Agent writes a hand-made `@RestController` for an API operation - operations come only from the spec
- Agent leaves a delegate method without `@PreAuthorize` - every operation needs a concrete role
- Agent types an ID as `String`/`UUID`/`Integer`, or a number as `string` - `Long` with the 2^53-1 maximum; `BigDecimal` for exact values
- Agent adds a `typeMappings` entry neither template-customizations.md nor `docs/design/` names, `x-java-type` or `x-des-id` - standard types, approved extensions only
- Agent sets `skipValidateSpec=true`, `skipDefaultInterface=true` or full supporting files - locked config
- Agent puts `@Transactional`, repositories or rules in the delegate - map and call one service method
- Agent adds `/v1/` to paths or uses OpenAPI 3.1 features - no path version, spec is 3.0.3
- Agent answers validation errors with 400 - field errors are 422, unreadable input 400
- Agent uses `@GetMapping`/`PUT`/`PATCH`/`DELETE` or `list…` for domain data, adds separate preview endpoints, or calls external systems inside a transaction - reads use `POST …/get|search`, commands `POST …/<verb-phrase>` with `meta.dryRun`, and side effects go through the outbox
- Agent forgets `@ApiResponses` (with `ApiTypeProblem` for 4xx except empty `401`) or defines a second problem schema (`ValidationProblem`) - declare every error response on the operation with one shared `ApiTypeProblem`/`ApiTypeViolation`
- Agent puts search terms in query parameters - `POST .../search` with `meta` in the body
- Agent forgets to commit the regenerated spec - CI freshness check fails
- Agent adds Jackson 2 to a module other than `api-spec` - Jackson 3 everywhere else

## Provenance

Rewritten for this application's Java base (JDK 25, Spring Boot 4, typed API model -> exported
OpenAPI 3.0.3 -> generated code). Generator settings and the delegate pattern derive from
[rrezartprebreza/spring-boot-skills](https://github.com/rrezartprebreza/spring-boot-skills)
(`skills/spring-boot-4/openapi-first`, `rest-api-conventions`), MIT License, (c) Rrezart Prebreza.
The export by a started model application, the type customizers and the template customizations
follow ADR-STACK-00003.
