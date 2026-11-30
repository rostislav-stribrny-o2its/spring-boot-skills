# Generator template customizations (controlled)

Part of `be-api-contract-first`. Every change against the original templates of the **pinned**
generator version is visible in Git and carried over on each generator upgrade (ADR-STACK-00003,
point 6). A change here is a controlled template change in its own pull request, never part of a
feature change.

## Layout

- Customized copies in `backend/openapi-templates-customization/JavaSpring/` (only the changed
  files; the rest falls back to the built-in templates). Each change is wrapped in
  `/* customization - <file> - BEGIN */` ... `/* customization - END */`.
- The originals of the pinned version are kept next to them in Git
  (`backend/openapi-templates-original/JavaSpring/`) so that every customization is a reviewable
  diff. They are unpacked by hand on each upgrade, not by the build:
  `./mvnw dependency:unpack -Dartifact=org.openapitools:openapi-generator:<version>
  -Dmdep.unpack.includes=JavaSpring/** -DoutputDirectory=openapi-templates-original` (run in
  `backend/`; `<version>` = `openapi-generator.version` of the parent POM).

## The default set

- **`generatedAnnotation.mustache`**: adds `@SuppressWarnings("unused")` before `@Generated`
  (silences warnings on generated code). Full file: `templates/generatedAnnotation.mustache`.
- **`pojo.mustache`**: generated DTOs get Lombok constructors. Copy the original of the pinned
  version, then:
  1. inside `{{#jackson}}{{#isClassnameSanitized}} ... {{/isClassnameSanitized}}{{/jackson}}`
     (near the top, before `{{>generatedAnnotation}}`) insert
     ```
     /* customization - pojo.mustache - BEGIN */
     @lombok.AllArgsConstructor
     @lombok.NoArgsConstructor
     /* customization - END */
     ```
     If the original of the pinned version has no such section, insert the block directly before
     `{{>generatedAnnotation}}` and say so in the pull request.
  2. delete the generated no-argument constructor and the "Constructor with only required
     parameters" block - they would clash with the Lombok constructors.

  The block applies only to sanitized class names; `modelNameSuffix: DtoGen` makes every model
  class sanitized (`apiNameSuffix: ApiGen` suffixes generated API interfaces/controllers/delegates). The original `@JsonTypeName` lines stay. These are the only Lombok annotations
  in generated code (`be-lombok`); never `@Data`.

- **`pojo.mustache`, presence tracking:** a missing required + nullable key is a 422 `REQUIRED`, an
  explicit `null` is accepted (the generator already emits no `@NotNull` for such a property). Every
  piece, each in its own BEGIN/END markers, re-applied on every generator upgrade:
  1. `@lombok.NoArgsConstructor(onConstructor_ = @JsonCreator)`: without it Jackson 3 deserializes
     through the all-args constructor, the setters never run and no presence is recorded;
  2. `@RequiredKeys({...})` (lib-web `app.lib.web.validation`) lists the required + nullable JSON
     keys; its validator only checks them against `presentKeys()`;
  3. `implements KeyPresence` replaces the `{{#-first}} implements` of `x-implements`;
  4. the `@JsonIgnore` field `presentKeys` (final, initialized, so the Lombok all-args constructor
     skips it) and its `@JsonIgnore` accessor, only on a class without `{{#parent}}` (a subtype
     inherits them, so every setter records into the one set the validator reads);
  5. the setter and the fluent setter of a required + nullable property add its key through
     `presentKeys()`.
  Guards: `RequiredKeysGuardTest` (spec ↔ `@RequiredKeys`), `GeneratorOutputTest` (fixture spec).

- **`api.mustache`**: the generated `@RequestMapping` carries no `produces` (both the
  `singleContentTypes` and the default branch); `consumes` stays. Every operation declares its errors
  as `application/problem+json`, so the generator would list them in `produces` and an operation
  without a success body (`204`) would answer `406` to `Accept: application/json` before the
  delegate runs. Success bodies negotiate from the return type, errors from `GlobalProblemHandler`.
  Copy the original of the pinned version, wrap `@RequestMapping( … )` in the BEGIN/END block and
  delete both `{{#hasProduces}},` + `produces = { … }{{/hasProduces}}` parts: the one starting at
  the end of the `value` line (whose `produces` line goes away) and the one starting after
  `{{^singleContentTypes}}` (its `produces` line goes away); `{{#hasConsumes}},` then follows
  `{{#singleContentTypes}}` and `{{^singleContentTypes}}` directly. Guard: `CounterControllerIT` sends `Accept: application/json` to a `204`
  operation and to its error.

## Generator settings in `backend/openapi-generator.json`

- **`typeMappings: { "UUID": "String" }`**: `meta.requestId` is optional and an invalid value is
  replaced by a server-generated one, never answered `400`; a `java.util.UUID` field would fail in
  Jackson before the delegate runs (ADR-STACK-00011, point 1).
- **Type mappings the application decides** (a month format, for example): only as its contract
  description in `docs/design/` states them, added beside `UUID` in `typeMappings`.
- **`schemaMappings: { "ApiTypeNoData": "app.backend.command.api.NoDataDto" }`**: an object without
  properties would be generated as `Object`, which `ArchitectureTest` `generatedDtosHaveTypedFields`
  forbids; the hand-written `NoDataDto` stands for "no common command data" (`data` of commands such
  as `removeCounters`).

## Switching

- **From `interfaceOnly`:** an earlier configuration with `interfaceOnly: true`,
  `skipDefaultInterface: true` and no `modelNameSuffix` is replaced by the settings table of
  `be-api-contract-first` §4 in one controlled change (its own PR, together with the template
  customizations); feature code written against the earlier interfaces moves into delegates in that PR.
- **From an earlier export:** when the `api-spec` export replaces an earlier one (e.g. a
  `be-service-public.json` written by an `exec-maven-plugin` run without a server), delete the old
  file and the old export execution in the same PR; the freshness check does not notice a stale
  file nobody writes any more.

## Upgrade

Unpack the new originals, diff old vs new originals, re-apply each BEGIN/END block, rebuild,
review the diff of generated code.
