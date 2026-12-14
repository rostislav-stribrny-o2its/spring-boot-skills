# Contract guards

Part of `be-api-contract-first`. The Maven part runs in `./mvnw -B -ntp clean verify`; the rest runs in
`backend/scripts/api-guards.sh [--base <git ref>] [--head <git ref>]` after `clean verify` (CI calls it on
every change of `backend/`, `frontend/` or `specs/`; locally run it from the repository root after a
model change — it needs `pnpm` in `frontend/` and `oasdiff` on the `PATH`).

| Guard | Where | Catches |
|---|---|---|
| Freshness: `specs/` equal a fresh export (in CI also committed as is) | `api-guards.sh` step 1 | spec not regenerated, model and spec drifting apart |
| Frontend types regenerated from the committed specs (only when `frontend/` changed) | `api-guards.sh` step 2 | stale generated TypeScript |
| Lint (Spectral) with the "Java-compatible OpenAPI" profile `backend/api-spec/spectral.yaml` + `backend/api-spec/spectral-exceptions.json` and fixture tests `backend/api-spec/spectral-tests/run.mjs` | `api-guards.sh` steps 3 & 3b | OpenAPI other than 3.0.x, operationId not camelCase or not unique, untyped schemas (accepts `oneOf` + `discriminator` base schemas), arrays without item type, 3.1/3.2-only constructs, schema name not `ApiType*`, missing/multiple tags or tag containing `Api`, `discriminator.mapping` keys not `UPPER_SNAKE_CASE` or reusing schema/class names (`error`); ADR-STACK-00010/00011/00004 design-principle rules (`POST`-only reads/commands outside exceptions, `kebab-case` commands with `{meta, expected, target, data}` and `CommandResult`/`JobRef`, no `anyOf`, complete `oneOf`+`discriminator`, restricted `allOf`, no path/query params, named concrete schemas, optional UUID `meta.requestId`, `ApiTypeProblem` `traceId`/`requestId` + `4xx`/`5xx` `application/problem+json` + empty `401`, `ApiTypeViolation` fields; these are `error` too) |
| Compatibility (`oasdiff breaking` + `removed_schemas`) against the base branch | `api-guards.sh` step 4 | breaking change (level `ERR`; a new enum value in a response is compatible, ADR-STACK-00004 point 6, so `backend/scripts/oasdiff-severity-levels.txt` lowers `response-property-enum-value-added` to `INFO`) or removed/renamed `components.schemas` name (`ADR-STACK-00013` point 7); passes only with the human-set PR label `api-breaking` (ADR-STACK-00004, point 12); which changes need it: [fields.md](fields.md) |
| Round trip: Java from the spec compiles (`backend-service`), TypeScript compiles without `any` in generated models/APIs (`frontend/scripts/check-generated-api-types.mjs`) | `verify`, frontend `pnpm typecheck` / build | invalid or ambiguous spec, untyped `any` in generated client |
| ArchUnit & rules over the model (`ModelRulesTest` in `api-model`) | `verify` | ID only `Long`, exact numbers only `BigDecimal`, `double` only measured values, no `float`, every `List`/`Set` with `@ArraySchema(schema = @Schema(implementation = <item type>))` and no plain `@Schema`, `ApiType` prefix on all schema-bearing types and operation refs, `@Schema(enumAsRef = true)`, no `@Schema(name = …)`, unique simple names, no models in root `app.api`, `UPPER_SNAKE_CASE` enum constants (`camelCase` for `*SortField`) and `@JsonSubTypes.Type(name = …)` + 1:1 `@Schema(discriminatorMapping)` codes, inheritance restricted to sealed subtype families, concrete named generic arguments |
| Export document check (`SpecDocumentTest` in `api-spec`, every exported group) | `verify` | OpenAPI 3.0.3 shape, `requireSchema` fails on missing expected schemas, `components.schemas` is a subset of non-root `app.api..` simple class names (catches renames in `SpecExportConfiguration`) |
| ArchUnit over generated classes and the backend (`be-archunit-rules`) | `verify` | `Object`/`Map<String,Object>` properties, `@PreAuthorize` on every delegate method, no own `@RestController`, no `app.api..` in `app.backend..` |
| Locked generator config | review | pinned version, the one config file, templates under Git, validation on |

Spectral has no rule for `maxLength`; length limits are a model rule (`@Size`, [fields.md](fields.md)).
The approved `x-` extension list belongs in `docs/design/`; while it does not exist, no `x-`
extension is approved.
