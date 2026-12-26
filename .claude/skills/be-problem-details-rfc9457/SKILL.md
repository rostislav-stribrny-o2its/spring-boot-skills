---
name: be-problem-details-rfc9457
description: >
  Java/Spring backend: use when mapping exceptions to HTTP error responses — the one global
  problem handler in lib-web, application/problem+json with type /problems/<code>, 422 field
  errors vs 400 unreadable input, 403 no-access vs operation-not-permitted, 409 business rule vs stale
  version, safe error texts and testing error responses.
---

# Problem Details - RFC 9457

ADR-STACK-00004 points 9, 10, 14, ADR-STACK-00011 points 1, 6, 8, and ADR-STACK-00012 points 1, 2, 6
fix the error contract, traceability, and `403` auditing of the API; this skill implements them.
There is **one** global handler (`GlobalProblemHandler`) in `lib-web`, which only `backend-service`
imports (`be-maven-reactor`), backed by the domain `Violation` shape and `RequestIdentityHolder` in
`lib-core` plus the correlation ID filter (`be-correlation-logging`). Nothing else builds error bodies.

## The contract (ADR-STACK-00004 points 9, 10, 14)

The table below shows the **stack defaults** in `ProblemVocabulary`. An application replaces type slugs,
member names, `409` structure (`perRuleType`), constraint codes, and integrity mappings in one place
from its design document (`docs/design/backend/api-rules.md`).

| Situation | Status | `type` (stack default) | Body |
|---|---|---|---|
| missing, invalid or expired token | `401` | — | **empty**; reason in `WWW-Authenticate` and `X-Correlation-Id` (`be-oauth2-resource-server`) |
| unreadable body / wrong parameter type | `400` | `/problems/invalid-input` | generic text, empty `errors[]` |
| invalid input (bean validation, field rules) | `422` | `/problems/validation-failed` | `errors[]`: list of `Violation` `{code, field, target, params, message?}` |
| person has no access to the application — on status endpoint **and** any other call | `403` | `/problems/no-access` | `reason` (`UNPAIRED` · `NO_ROLE` · application entry-ban reason, *example:* `SUSPENDED`); audited |
| missing permission for operation or visible record | `403` | `/problems/operation-not-permitted` | generic text; audited via `AccessDeniedAuditHook` |
| not found, or record outside read scope (ADR-STACK-00010, point 13) | `404` | `/problems/not-found` | fixed noun, no ID |
| business rule violated | `409` | `/problems/rule-violation`, or `/problems/<rule-code>` with `perRuleType=true` | `errors[]` of `Violation` (`code`, optional `field`/`target`, `params`, debug-only `message`) |
| stale record version (optimistic lock) | `409` | `/problems/stale-version` | `errors[]` naming every stale record in `target` (service `expected` check); empty fallback on `OptimisticLockingFailureException`; no retry (ADR-STACK-00005 point 14) |
| database constraint violation | `409` | mapped rule type or `/problems/integrity-violation` | mapped `Violation` in `errors[]` via `IntegrityViolationMapper`, or generic fallback with empty `errors[]` |
| unexpected | `500` | `/problems/internal-error` | generic text; full exception logged once at `ERROR` |

- Every error body is `application/problem+json` (`ApiTypeProblem` / `ApiTypeViolation` in the API
  model per ADR-STACK-00013); every response (including `401` and filter-chain `403`) carries
  `X-Correlation-Id` set by `CorrelationIdFilter`.
- Every `Problem` body carries the trace ID (`traceId` by default, equal to `X-Correlation-Id`, 32
  lower-case hex) and the request identity (`requestId`, UUID) as extension members (ADR-STACK-00011,
  point 6; ADR-STACK-00004, point 9); the backend creates `requestId` at request entry and keeps it
  whenever the client supplies none or an invalid UUID.
- An unknown request parameter is ignored, never `400`. No `423`, no `429`.
- Texts **never repeat submitted values** (search terms, IDs, personal data) and never carry exception
  text, SQL or class names (ADR-STACK-00004, points 9 and 14). Framework messages can echo input
  (`Failed to convert value 'abc'`), so `createResponseEntity` replaces them with the status phrase.
- `Violation.message` is debug-only (`app.problem.include-debug-message=false` on TEST/PROD omits it).
  A list in a single `params` value is formatted sorted ascending, comma-separated without spaces
  (`Violation.formatList`).
- A record outside the user's read scope answers `404`; a forbidden operation on a visible record
  answers `403` (ADR-STACK-00010, point 13). A bulk row is marked by `field` (RFC 6901 JSON Pointer)
  and `target` (`EntityRef`).

## Implementation

Templates:
- `templates/Violation.java` (`lib-core`: `EntityRef`, `Violation`, `JsonPointers`,
  `RequestIdentityHolder` — no web dependency, shared by services and jobs; add
  `org.slf4j:slf4j-api` to `backend/lib-core/pom.xml` for MDC)
- `templates/ProblemVocabulary.java` (`lib-web`: `ProblemVocabulary`, `ConstraintCodeMapper`,
  `IntegrityViolationMapper`, `AccessDeniedAuditHook`, `AccessLogAttributes`, `RequestIdentityFilter`,
  `RequestIdentityBodyAdvice`)
- `templates/ProblemException.java` (`lib-web`: `ProblemKind`, `ProblemException`,
  `NotFoundException`, `BusinessRuleException`, `StaleVersionException` — zero `org.springframework.http`
  imports per `BACKEND-008`)
- `templates/GlobalProblemHandler.java` (`lib-web`)
- `examples/bad-exception-handler.java`

```yaml
spring:
  mvc:
    problemdetails:
      enabled: true      # Spring's own framework error handling, extended by the handler

app:
  problem:
    include-debug-message: false   # omit Violation.message on TEST and PROD (true on LOCAL if needed)
```

- **One violation model:** `Violation` and `EntityRef` live in `lib-core` so services and scheduled
  jobs build violations without depending on web classes. MapStruct maps `Violation` 1:1 to
  `ApiTypeViolation` (for `CommandResult.warnings[]`); `GlobalProblemHandler` serializes `Violation`
  directly in `Problem.errors[]` — no third shape exists.
- **One request-identity holder:** `RequestIdentityFilter` (registered after `CorrelationIdFilter` and
  before Spring Security) calls `RequestIdentityHolder.initGenerated()` at request start and clears in
  `finally`. `RequestIdentityBodyAdvice` (`RequestBodyAdviceAdapter`) runs right after body
  deserialization — before `@Valid` — and accepts `meta.requestId` only after strict UUID validation
  (ADR-STACK-00011 points 1, 8). Unreadable JSON (`400`), missing/invalid UUIDs, and filter-chain `403`
  denials keep the backend-generated UUID. Handler, `AccessLogAttributes`, audit, and `CommandResult`
  all read `RequestIdentityHolder.current()`.
- **One replaceable vocabulary and mappers:** `ProblemVocabulary` (`@ConfigurationProperties("app.problem")`
  or `@Bean`), `ConstraintCodeMapper`, and `IntegrityViolationMapper` hold all type slugs, member names
  (`traceIdMember`, `requestIdMember`), `perRuleType`, and constraint mappings in one place in `lib-web`.
  `GlobalProblemHandler` never hard-codes application-specific types or `409` mode.
- **Validation (`422`):** `handleMethodArgumentNotValid` (body `@Valid`),
  `handleHandlerMethodValidationException` (path/query), and `handleConstraintViolation` (`@Validated`
  interfaces) convert field paths (`items[0].name`) to RFC 6901 JSON Pointers (`/items/0/name`) via
  `JsonPointers` and map constraint names through `ConstraintCodeMapper`.
- **Services and exceptions:** Services throw `ProblemException` subclasses carrying `ProblemKind` and
  `List<Violation>`, never HTTP statuses (`BACKEND-008`). For `expected` version mismatches, services
  throw `StaleVersionException` naming every stale record in `errors[].target` (ADR-STACK-00004 point 10);
  Spring's `OptimisticLockingFailureException` remains the targetless fallback. A step-0b structure check throws
  `ValidationFailedException` (`422`, violations kept with their own `code` and `params`), and so does a
  service for a limit held in data that the model cannot express (ADR-STACK-00004 point 9); any other range
  stays bean validation (DB-009). A deadlock is retried
  once around the transaction (`be-transactional-patterns`); a deadlock the retry does not resolve and a lock
  wait timeout (SQLSTATE `40P01`, `55P03` anywhere in the cause chain) end as `409` rule-violation with
  `ProblemVocabulary.lockConflictCode` and no `target` (ADR-STACK-00015 point 6); `40001` stays `500`.
- **Integrity violations:** `DataIntegrityViolationException` logs only the constraint name at `DEBUG`
  (never driver message — it can carry row values — and never `WARN`/`ERROR`), then checks
  `IntegrityViolationMapper` to emit a domain rule `409` or the generic integrity `409`.
- **Log levels & access line (ADR-STACK-00012 point 6):** An expected `4xx` (integrity `409` included)
  never logs `ERROR` or `WARN`. Every response built by `GlobalProblemHandler` passes the `Problem`
  type and violation codes (codes only, never `params` or input values) through `AccessLogAttributes` on
  `HttpServletRequest` for the boundary `INFO` access line.
- **Audit of `403` (ADR-STACK-00012 points 1, 2):** `GlobalProblemHandler` invokes
  `AccessDeniedAuditHook` on both `AccessDeniedException` (`@PreAuthorize` or security-chain
  `AccessDeniedHandler` via `HandlerExceptionResolver`) and `NoAccessException` (`ProblemKind.NO_ACCESS`).
  Once the audit module registers a `@Transactional(propagation = Propagation.REQUIRES_NEW)` hook bean,
  every `403` is audited in its own transaction, including during `meta.dryRun = true` previews.
- **500 & 401:** `401` is answered by the security resource server with an empty body and
  `X-Correlation-Id`. Unhandled exceptions log once at `ERROR` with stack trace (`be-correlation-logging`)
  and return a generic `500` enriched with `traceId`, `requestId`, and empty `errors[]`.
- Every operation declares its error responses in the API model (`be-api-contract-first`).

## Verification

Through the generated controller, filters, and real `GlobalProblemHandler` (the shared web slice and unit tests,
`be-testing-conventions`):
- Declared operation errors; `422` body and parameter validation returning `errors[]` of `Violation`
  with RFC 6901 JSON Pointer `field` (e.g. `items[0].name` -> `/items/0/name`), mapped `code`, `params`,
  and omitted `message` when `include-debug-message=false`.
- `409` `BusinessRuleException` returning `Violation` `errors[]` (with `params` and optional `field`/`target`),
  plus `StaleVersionException` naming every stale record in `errors[].target` and
  `OptimisticLockingFailureException` fallback without targets.
- Mapped PostgreSQL constraint in `DataIntegrityViolationException` returning the mapped `Violation` `409`;
  unmapped constraint returning generic integrity `409`; neither leaks driver details nor logs `WARN`.
- `400` for malformed JSON and wrong parameter type with generic detail and no submitted values.
- Every error body carrying `requestId` and `traceId` equal to `X-Correlation-Id` and the access log line,
  including `403` (`/problems/no-access` with `reason` and `/problems/operation-not-permitted`) from the security
  filter chain; `AccessLogAttributes` populated with type and violation codes only.
- Missing or invalid `meta.requestId` (and unreadable JSON `400`) replaced by the backend-generated UUID.
- Log capture proving no `WARN` or `ERROR` line is written for any `4xx` response (including `409` integrity).
- `403` invoking `AccessDeniedAuditHook` in its own transaction, including in `meta.dryRun = true` previews.
- `401` with an empty body and `X-Correlation-Id`; `500` logged once at `ERROR` without leaking internals.

## Gotchas

- Agent answers validation errors with `400` — field errors are `422`; `400` only for unreadable input
- Agent uses an absolute `type` (`https://…/errors/…`) or `about:blank` — always `/problems/<code>`
- Agent hard-codes application type slugs, member names, or `409` mode in `GlobalProblemHandler` — read `ProblemVocabulary`
- Agent puts `Violation` or `RequestIdentityHolder` in `lib-web` — they belong in `lib-core` so services and jobs share them
- Agent parses `meta.requestId` inside a delegate instead of `RequestBodyAdviceAdapter` — `422` validation fails before the delegate runs and loses the client `requestId`
- Agent puts an unvalidated `meta.requestId` into `MDC` — validate canonical UUID format first
- Agent logs `WARN` or `e.getMessage()` on `DataIntegrityViolationException` or `4xx` — expected `4xx` is never `WARN`/`ERROR`; `DEBUG` constraint name only
- Agent skips `StaleVersionException` and relies only on `OptimisticLockingFailureException` — `expected` checks must name every stale record in `errors[].target`
- Agent skips `AccessDeniedAuditHook` on `NoAccessException` or `meta.dryRun = true` previews — every `403` must audit in its own transaction (`REQUIRES_NEW`)
- Agent returns one generic `403` for a suspended person — `/problems/no-access` with `reason`
- Agent writes a second `@RestControllerAdvice` or builds error bodies in a delegate — one handler in `lib-web`
- Agent puts submitted values, IDs, or search terms into `detail` or `params` — sanitized texts only
- Agent relies on advice for filter exceptions without delegating — `lib-security`'s `AccessDeniedHandler` hands them to `HandlerExceptionResolver`
- Agent puts `GlobalProblemHandler` into `lib-core` — `scheduler-service` has no web layer; handler lives in `lib-web`
- Agent returns internal exception messages in `500` responses — log once at `ERROR` privately and return generic detail

## Official sources

- [RFC 9457](https://www.rfc-editor.org/rfc/rfc9457.html)
- [Spring MVC error responses](https://docs.spring.io/spring-framework/reference/web/webmvc/mvc-ann-rest-exceptions.html)

## Provenance

Adapted for this application's Java base (JDK 25, Spring Boot 4) and ADR-STACK-00004 point 9.
Source: [rrezartprebreza/spring-boot-skills](https://github.com/rrezartprebreza/spring-boot-skills)
(its Spring Boot 4 Problem Details skill), MIT License, © Rrezart Prebreza (see `LICENSE.txt`).
Changes: statuses and types per ADR-STACK-00004 (422/400, two 403 types, two 409 types, relative
`/problems/<code>`), handler in `lib-web`, safe texts, integrity violations; example domain
exceptions replaced by `ProblemException`.
