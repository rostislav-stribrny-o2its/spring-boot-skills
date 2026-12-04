// Template (api-model): the marker that decides which spec file an endpoint interface lands in,
// the model's "not implemented" exception and one endpoint interface as an example.
// Three files in package app.api; split them when copying. Not yet verified by a build in this repository.

// ---- app/api/ApiSpec.java ----
package app.api;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Puts the operations of one endpoint interface into one spec file:
 * specs/<app>/openapi/<visibility>/<area>/<module>-service-<visibility>.json (ADR-STACK-00003, point 3).
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)   // springdoc reads it at export time
@Target(ElementType.TYPE)
public @interface ApiSpec {

    /** API area: a folder name from the list of areas in docs/design/backend/ (e.g. "main"). */
    String area();

    /** Who may call the interface (example: an application may start with PUBLIC only). */
    Visibility visibility();

    /** Application without its "-service" suffix: "backend". */
    String module();

    enum Visibility { PUBLIC, SERVER, INTERNAL }
}

// ---- app/api/NotImplementedException.java ----
package app.api;

/** Thrown by the default methods of endpoint interfaces; the model has no logic. */
public class NotImplementedException extends RuntimeException {
    public NotImplementedException() {
        super("API model only - implemented in backend-service from the generated code");
    }
}

// ---- app/api/main/user/UsersEndpoint.java (status-endpoint exception: GET /api/users/me) ----
package app.api.main.user;

import app.api.ApiSpec;
import app.api.ApiSpec.Visibility;
import app.api.NotImplementedException;
import app.api.core.ApiTypeProblem;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;

@ApiSpec(area = "main", visibility = Visibility.PUBLIC, module = "backend")
@Tag(name = "Users")                       // one tag (no "Api") = one generated UsersApiGen / UsersApiGenDelegate
@RequestMapping("/api/users")              // no version segment (ADR-STACK-00004, point 12)
public interface UsersEndpoint {

    @Operation(operationId = "getMe", summary = "Identity, roles and permissions of the caller")
    @ApiResponses({
        @ApiResponse(responseCode = "200", description = "Caller identity and permissions"),
        @ApiResponse(responseCode = "401", description = "Missing or invalid bearer token"),
        @ApiResponse(
                responseCode = "403",
                description = "Caller has no application access",
                content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ApiTypeProblem.class)))
    })
    @GetMapping("/me")                     // status-endpoint exception only (ADR-STACK-00002, ADR-STACK-00010)
    default ApiTypeUserResponse getMe() {  // record app.api.main.user.ApiTypeUserResponse -> generated ApiTypeUserResponseDtoGen
        throw new NotImplementedException();
    }
}

// ---- Shared contract types (app/api/core/ — application may rename concepts in docs/design/, always ApiType*) ----
// package app.api.core;
// public record ApiTypeRequestMeta(
//         @Schema(format = "uuid", nullable = true) @Nullable String requestId) {}
// public record ApiTypeCommandMeta(
//         @Schema(format = "uuid", nullable = true) @Nullable String requestId,
//         boolean dryRun) {}
// public record ApiTypeEntityRef(
//         @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) ApiTypeRecordKind kind, // @Schema(enumAsRef = true) extensible enum
//         @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED, maximum = "9007199254740991") Long id,
//         @Max(9007199254740991L) @Schema(nullable = true, maximum = "9007199254740991") @Nullable Long version) {}
// public record ApiTypeRecordTarget(
//         @NotNull @Valid ApiTypeEntityRef ref) {}
// public record ApiTypeViolation(
//         @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String code,
//         @Schema(requiredMode = Schema.RequiredMode.REQUIRED, nullable = true) @Nullable String field,
//         @Schema(requiredMode = Schema.RequiredMode.REQUIRED, nullable = true) @Nullable ApiTypeEntityRef target,
//         @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Map<String, String> params,
//         @Schema(nullable = true) @Nullable String message) {}
// public record ApiTypeProblem(
//         @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String type,
//         @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String title,
//         int status,
//         @Schema(requiredMode = Schema.RequiredMode.REQUIRED, nullable = true) @Nullable String detail,
//         @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String traceId,
//         @Schema(requiredMode = Schema.RequiredMode.REQUIRED, format = "uuid") String requestId,
//         @Schema(nullable = true) @Nullable String reason, // set on 403 no-access (UNPAIRED, NO_ROLE, ...)
//         @ArraySchema(arraySchema = @Schema(requiredMode = Schema.RequiredMode.REQUIRED),
//                 schema = @Schema(implementation = ApiTypeViolation.class)) List<ApiTypeViolation> errors) {}
// public record ApiTypeAffectedRecord(
//         @Schema(requiredMode = Schema.RequiredMode.REQUIRED) ApiTypeEntityRef ref,
//         @Schema(requiredMode = Schema.RequiredMode.REQUIRED) ApiTypeChangeKind change) {} // @Schema(enumAsRef = true) enum
// public record ApiTypeCommandResult(
//         boolean applied,
//         @ArraySchema(arraySchema = @Schema(requiredMode = Schema.RequiredMode.REQUIRED),
//                 schema = @Schema(implementation = ApiTypeAffectedRecord.class)) List<ApiTypeAffectedRecord> affected,
//         @ArraySchema(arraySchema = @Schema(requiredMode = Schema.RequiredMode.REQUIRED),
//                 schema = @Schema(implementation = ApiTypeViolation.class)) List<ApiTypeViolation> warnings,
//         @Schema(requiredMode = Schema.RequiredMode.REQUIRED, format = "uuid") String requestId) {}
// public record ApiTypeJobRef(
//         @Schema(requiredMode = Schema.RequiredMode.REQUIRED, maximum = "9007199254740991") Long id) {}
// public record ApiTypeJobStatus(
//         @Schema(requiredMode = Schema.RequiredMode.REQUIRED) ApiTypeJobState status,
//         @Schema(requiredMode = Schema.RequiredMode.REQUIRED, nullable = true) @Nullable Integer progressPercent,
//         @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant createdAt,
//         @Schema(requiredMode = Schema.RequiredMode.REQUIRED, nullable = true) @Nullable Instant startedAt,
//         @Schema(requiredMode = Schema.RequiredMode.REQUIRED, nullable = true) @Nullable Instant finishedAt,
//         @Schema(requiredMode = Schema.RequiredMode.REQUIRED, nullable = true) @Nullable ApiTypeCommandResult result,
//         @Schema(requiredMode = Schema.RequiredMode.REQUIRED, nullable = true) @Nullable ApiTypeProblem problem,
//         @Schema(requiredMode = Schema.RequiredMode.REQUIRED, nullable = true) @Nullable ApiTypeEntityRef resultRef,
//         @Schema(requiredMode = Schema.RequiredMode.REQUIRED, nullable = true) @Nullable Instant expiresAt) {}

// ---- app/api/main/project/ProjectsEndpoint.java (domain reads & commands: ADR-STACK-00010, ADR-STACK-00011) ----
// package app.api.main.project;
//
// @ApiSpec(area = "main", visibility = Visibility.PUBLIC, module = "backend")
// @Tag(name = "Projects")                  // -> ProjectsApiGen / ProjectsApiGenDelegate / ProjectsApiDelegateImpl
// @RequestMapping("/api/projects")
// public interface ProjectsEndpoint {
//
//     @Operation(operationId = "searchProjects", summary = "Search projects with read scope and DB paging")
//     @ApiResponses({
//         @ApiResponse(responseCode = "200", description = "Paged search result"),
//         @ApiResponse(responseCode = "400", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ApiTypeProblem.class))),
//         @ApiResponse(responseCode = "401", description = "Missing or invalid bearer token"),
//         @ApiResponse(responseCode = "403", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ApiTypeProblem.class))),
//         @ApiResponse(responseCode = "422", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ApiTypeProblem.class)))
//     })
//     @PostMapping("/search")
//     default ApiTypeProjectSearchResult searchProjects(@Valid @RequestBody ApiTypeProjectSearchRequest body) {
//         throw new NotImplementedException(); // body holds { meta: ApiTypeRequestMeta, filter, sort, page (default 50, max 500) }
//     }
//
//     @Operation(operationId = "approveProject", summary = "Approve selected projects (supports meta.dryRun preview)")
//     @ApiResponses({
//         @ApiResponse(responseCode = "200", description = "Command applied or previewed"),
//         @ApiResponse(responseCode = "400", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ApiTypeProblem.class))),
//         @ApiResponse(responseCode = "401", description = "Missing or invalid bearer token"),
//         @ApiResponse(responseCode = "403", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ApiTypeProblem.class))),
//         @ApiResponse(responseCode = "404", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ApiTypeProblem.class))),
//         @ApiResponse(responseCode = "409", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ApiTypeProblem.class))),
//         @ApiResponse(responseCode = "422", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ApiTypeProblem.class)))
//     })
//     @PostMapping("/approve")
//     default ApiTypeCommandResult approveProject(@Valid @RequestBody ApiTypeApproveProjectCommand body) {
//         throw new NotImplementedException(); // body holds { meta: ApiTypeCommandMeta, expected, target, data }
//     }
// }
