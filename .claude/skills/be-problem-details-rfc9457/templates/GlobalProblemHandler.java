package app.lib.web.error;

import app.lib.core.context.RequestIdentityHolder;
import app.lib.core.error.JsonPointers;
import app.lib.core.error.Violation;
import app.lib.web.CorrelationIdFilter;
import app.lib.web.error.AccessDeniedAuditHook.DeniedAccessEvent;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.ElementKind;
import jakarta.validation.Path;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.postgresql.util.PSQLException;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/**
 * The one global error handler of backend-service (lib-web, ADR-STACK-00004 points 9, 10, 14;
 * ADR-STACK-00011 points 1, 6; ADR-STACK-00012 points 1, 2, 6).
 *
 * - every error body is application/problem+json with type from ProblemVocabulary;
 * - carries errors[] of Violation ({code, field, target, params, message?}), traceId (= X-Correlation-Id),
 *   and requestId (= RequestIdentityHolder.current()), and exposes type + violation codes to the access log;
 * - expected 4xx responses (including integrity 409) never log ERROR or WARN;
 * - every 403 refusal invokes AccessDeniedAuditHook (for own-transaction auditing, also in previews);
 * - texts never repeat submitted values; integrity driver messages are never logged or returned;
 * - 401 is not produced here: the security chain answers it with an empty body.
 */
@Slf4j
@RestControllerAdvice
public class GlobalProblemHandler extends ResponseEntityExceptionHandler {

    static final HttpStatusCode UNPROCESSABLE = HttpStatusCode.valueOf(422);

    private final ProblemVocabulary vocabulary;
    private final ConstraintCodeMapper constraintCodeMapper;
    private final IntegrityViolationMapper integrityViolationMapper;
    private final AccessDeniedAuditHook auditHook;

    public GlobalProblemHandler() {
        this(
                ProblemVocabulary.defaults(),
                ConstraintCodeMapper.upperSnakeCase(),
                IntegrityViolationMapper.none(),
                AccessDeniedAuditHook.noOp());
    }

    public GlobalProblemHandler(
            ProblemVocabulary vocabulary,
            ConstraintCodeMapper constraintCodeMapper,
            IntegrityViolationMapper integrityViolationMapper,
            AccessDeniedAuditHook auditHook) {
        this.vocabulary = vocabulary;
        this.constraintCodeMapper = constraintCodeMapper;
        this.integrityViolationMapper = integrityViolationMapper;
        this.auditHook = auditHook;
    }

    @Autowired
    public GlobalProblemHandler(
            ObjectProvider<ProblemVocabulary> vocabularyProvider,
            ObjectProvider<ConstraintCodeMapper> constraintCodeMapperProvider,
            ObjectProvider<IntegrityViolationMapper> integrityViolationMapperProvider,
            ObjectProvider<AccessDeniedAuditHook> auditHookProvider) {
        this(
                vocabularyProvider.getIfAvailable(ProblemVocabulary::defaults),
                constraintCodeMapperProvider.getIfAvailable(ConstraintCodeMapper::upperSnakeCase),
                integrityViolationMapperProvider.getIfAvailable(IntegrityViolationMapper::none),
                auditHookProvider.getIfAvailable(AccessDeniedAuditHook::noOp));
    }

    @ExceptionHandler(ProblemException.class)
    ProblemDetail handleProblem(
            ProblemException ex, HttpServletRequest request, HttpServletResponse response) {
        String typeSlug = switch (ex.kind()) {
            case NOT_FOUND -> vocabulary.notFoundType();
            case STALE_VERSION -> vocabulary.staleVersionType();
            case NO_ACCESS -> vocabulary.noAccessType();
            case RULE_VIOLATION -> vocabulary.usePerRuleType() && ex.code() != null && !ex.code().isBlank()
                    ? ProblemVocabulary.toTypeSlug(ex.code())
                    : vocabulary.ruleViolationType();
        };
        ProblemDetail problem = buildProblem(
                statusOf(ex.kind()),
                typeSlug,
                ex.getMessage(),
                ex.violations(),
                ex.properties(),
                request,
                response);
        if (ex.kind() == ProblemKind.NO_ACCESS) {
            Object rawReason = ex.properties().get("reason");
            recordDeniedAudit(problem, rawReason instanceof String s ? s : null, request, response);
        }
        return problem;
    }

    private static HttpStatus statusOf(ProblemKind kind) {
        return switch (kind) {
            case NOT_FOUND -> HttpStatus.NOT_FOUND;
            case RULE_VIOLATION, STALE_VERSION -> HttpStatus.CONFLICT;
            case NO_ACCESS -> HttpStatus.FORBIDDEN;
        };
    }

    /** Fallback when JPA/JDBC optimistic locking fires without a service-level StaleVersionException. */
    @ExceptionHandler(OptimisticLockingFailureException.class)
    ProblemDetail handleStaleVersion(
            OptimisticLockingFailureException ex, HttpServletRequest request, HttpServletResponse response) {
        return buildProblem(
                HttpStatus.CONFLICT,
                vocabulary.staleVersionType(),
                "The record was changed meanwhile; reload it",
                List.of(),
                Map.of(),
                request,
                response);
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    ProblemDetail handleIntegrity(
            DataIntegrityViolationException ex, HttpServletRequest request, HttpServletResponse response) {
        String constraint = constraintName(ex);
        log.debug("Integrity violation constraint={}", constraint);
        Optional<Violation> mapped = integrityViolationMapper.map(constraint);
        if (mapped.isPresent()) {
            Violation violation = mapped.get();
            String typeSlug = vocabulary.usePerRuleType()
                    ? ProblemVocabulary.toTypeSlug(violation.code())
                    : vocabulary.ruleViolationType();
            return buildProblem(
                    HttpStatus.CONFLICT,
                    typeSlug,
                    "The change violates a data rule",
                    List.of(violation),
                    Map.of(),
                    request,
                    response);
        }
        return buildProblem(
                HttpStatus.CONFLICT,
                vocabulary.integrityViolationType(),
                "The change violates a data rule",
                List.of(),
                Map.of(),
                request,
                response);
    }

    /** Covers both @PreAuthorize denials and security filter-chain denials delegated via HandlerExceptionResolver. */
    @ExceptionHandler(AccessDeniedException.class)
    ProblemDetail handleAccessDenied(
            AccessDeniedException ex, HttpServletRequest request, HttpServletResponse response) {
        ProblemDetail problem = buildProblem(
                HttpStatus.FORBIDDEN,
                vocabulary.accessDeniedType(),
                "Missing permission for this operation",
                List.of(),
                Map.of(),
                request,
                response);
        recordDeniedAudit(problem, null, request, response);
        return problem;
    }

    /** Parameter constraints on @Validated interfaces (such as generated *ApiGen) throw ConstraintViolationException. */
    @ExceptionHandler(ConstraintViolationException.class)
    ResponseEntity<Object> handleConstraintViolation(
            ConstraintViolationException ex, HttpServletRequest request, HttpServletResponse response) {
        List<Violation> errors = ex.getConstraintViolations().stream()
                .map(v -> Violation.forField(
                        constraintCodeMapper.map(
                                v.getConstraintDescriptor().getAnnotation().annotationType().getSimpleName()),
                        toJsonPointer(v),
                        Map.of(),
                        debugMessage(v.getMessage())))
                .toList();
        ProblemDetail problem = buildProblem(
                UNPROCESSABLE,
                vocabulary.validationType(),
                "The request has invalid fields",
                errors,
                Map.of(),
                request,
                response);
        return ResponseEntity.status(UNPROCESSABLE).body(problem);
    }

    @ExceptionHandler(Exception.class)
    ProblemDetail handleUnexpected(
            Exception ex, HttpServletRequest request, HttpServletResponse response) {
        log.error("Unhandled exception method={} path={}", request.getMethod(), request.getRequestURI(), ex);
        return buildProblem(
                HttpStatus.INTERNAL_SERVER_ERROR,
                vocabulary.internalErrorType(),
                "Unexpected error",
                List.of(),
                Map.of(),
                request,
                response);
    }

    /** Body validation (@Valid on the generated controller's parameters). */
    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(
            MethodArgumentNotValidException ex, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        List<Violation> errors = ex.getBindingResult().getFieldErrors().stream()
                .map(e -> Violation.forField(
                        constraintCodeMapper.map(e.getCode()),
                        JsonPointers.fromPropertyPath(e.getField()),
                        Map.of(),
                        debugMessage(e.getDefaultMessage())))
                .toList();
        return invalidResponse(errors, headers, request);
    }

    /** Parameter validation (@Min, @Max, ... on path and query parameters). */
    @Override
    protected ResponseEntity<Object> handleHandlerMethodValidationException(
            HandlerMethodValidationException ex, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        List<Violation> errors = ex.getParameterValidationResults().stream()
                .flatMap(r -> r.getResolvableErrors().stream().map(e -> {
                    String[] codes = e.getCodes();
                    String lastCode = codes == null || codes.length == 0 ? null : codes[codes.length - 1];
                    return Violation.forField(
                            constraintCodeMapper.map(lastCode),
                            JsonPointers.fromPropertyPath(r.getMethodParameter().getParameterName()),
                            Map.of(),
                            debugMessage(e.getDefaultMessage()));
                }))
                .toList();
        return invalidResponse(errors, headers, request);
    }

    /** Avoids ResponseEntityExceptionHandler's pageNotFoundLogger.warn on 405 (ADR-STACK-00012 point 6). */
    @Override
    protected ResponseEntity<Object> handleHttpRequestMethodNotSupported(
            HttpRequestMethodNotSupportedException ex, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        HttpHeaders updatedHeaders = new HttpHeaders();
        updatedHeaders.putAll(headers);
        if (ex.getSupportedHttpMethods() != null && !ex.getSupportedHttpMethods().isEmpty()) {
            updatedHeaders.setAllow(ex.getSupportedHttpMethods());
        }
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(
                status, HttpStatus.METHOD_NOT_ALLOWED.getReasonPhrase());
        return createResponseEntity(problem, updatedHeaders, status, request);
    }

    /** Framework errors (400 unreadable body / type mismatch, 404, 405, ...): configured type and generic text. */
    @Override
    protected ResponseEntity<Object> createResponseEntity(
            @Nullable Object body, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        if (body instanceof ProblemDetail problem) {
            URI type = problem.getType();
            if (type == null || "about:blank".equals(type.toString())) {
                HttpStatus known = HttpStatus.resolve(status.value());
                String phrase = known == null ? "Error" : known.getReasonPhrase();
                problem.setType(vocabulary.typeUri(frameworkTypeSlug(status, phrase)));
                problem.setDetail(phrase);   // framework details can echo submitted values
            }
            ensureEnriched(problem, List.of(), servletRequest(request), servletResponse(request));
        }
        return super.createResponseEntity(body, headers, status, request);
    }

    private ResponseEntity<Object> invalidResponse(
            List<Violation> errors, HttpHeaders headers, WebRequest webRequest) {
        ProblemDetail problem = buildProblem(
                UNPROCESSABLE,
                vocabulary.validationType(),
                "The request has invalid fields",
                errors,
                Map.of(),
                servletRequest(webRequest),
                servletResponse(webRequest));
        return ResponseEntity.status(UNPROCESSABLE).headers(headers).body(problem);
    }

    private ProblemDetail buildProblem(
            HttpStatusCode status,
            String typeSlug,
            @Nullable String detail,
            List<Violation> violations,
            Map<String, Object> extraProperties,
            @Nullable HttpServletRequest request,
            @Nullable HttpServletResponse response) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setType(vocabulary.typeUri(typeSlug));
        if (extraProperties != null) {
            extraProperties.forEach(problem::setProperty);
        }
        List<Violation> sanitized = Violation.sanitizeAll(violations, vocabulary.debugMessageEnabled());
        problem.setProperty("errors", sanitized);
        attachCorrelationAndAccessLog(problem, sanitized, request, response);
        return problem;
    }

    private void ensureEnriched(
            ProblemDetail problem,
            List<Violation> fallbackViolations,
            @Nullable HttpServletRequest request,
            @Nullable HttpServletResponse response) {
        Map<String, Object> props = problem.getProperties();
        List<Violation> violations = fallbackViolations;
        if (props != null && props.get("errors") instanceof List<?> existing) {
            @SuppressWarnings("unchecked")
            List<Violation> typed = (List<Violation>) existing;
            violations = typed;
        } else {
            violations = Violation.sanitizeAll(fallbackViolations, vocabulary.debugMessageEnabled());
            problem.setProperty("errors", violations);
        }
        attachCorrelationAndAccessLog(problem, violations, request, response);
    }

    private void attachCorrelationAndAccessLog(
            ProblemDetail problem,
            List<Violation> sanitizedViolations,
            @Nullable HttpServletRequest request,
            @Nullable HttpServletResponse response) {
        problem.setProperty(vocabulary.traceIdMember(), resolveTraceId(response));
        problem.setProperty(vocabulary.requestIdMember(), RequestIdentityHolder.current());
        if (problem.getType() != null) {
            AccessLogAttributes.recordOutcome(request, problem.getType().toString(), sanitizedViolations);
        }
    }

    private void recordDeniedAudit(
            ProblemDetail problem,
            @Nullable String reason,
            HttpServletRequest request,
            HttpServletResponse response) {
        auditHook.recordDenied(new DeniedAccessEvent(
                problem.getType() == null ? "" : problem.getType().toString(),
                reason,
                RequestIdentityHolder.current(),
                resolveTraceId(response),
                request.getMethod(),
                request.getRequestURI()));
    }

    private String frameworkTypeSlug(HttpStatusCode status, String phrase) {
        int code = status.value();
        if (code == HttpStatus.BAD_REQUEST.value()) {
            return vocabulary.badRequestType();
        }
        if (code == HttpStatus.NOT_FOUND.value()) {
            return vocabulary.notFoundType();
        }
        if (code == UNPROCESSABLE.value()) {
            return vocabulary.validationType();
        }
        if (code == HttpStatus.FORBIDDEN.value()) {
            return vocabulary.accessDeniedType();
        }
        if (code == HttpStatus.INTERNAL_SERVER_ERROR.value()) {
            return vocabulary.internalErrorType();
        }
        return phrase.toLowerCase(Locale.ROOT).replace(' ', '-');
    }

    private @Nullable String debugMessage(@Nullable String message) {
        return vocabulary.debugMessageEnabled() ? safe(message) : null;
    }

    private static String resolveTraceId(@Nullable HttpServletResponse response) {
        String header = response == null ? null : response.getHeader(CorrelationIdFilter.HEADER);
        if (header != null && !header.isBlank()) {
            return header;
        }
        String mdc = MDC.get("traceId");
        if (mdc != null && !mdc.isBlank()) {
            return mdc;
        }
        String fallback = UUID.randomUUID().toString().replace("-", "");
        if (response != null) {
            response.setHeader(CorrelationIdFilter.HEADER, fallback);
        }
        return fallback;
    }

    private static @Nullable HttpServletRequest servletRequest(WebRequest request) {
        return request instanceof ServletWebRequest swr ? swr.getRequest() : null;
    }

    private static @Nullable HttpServletResponse servletResponse(WebRequest request) {
        return request instanceof ServletWebRequest swr ? swr.getResponse() : null;
    }

    private static @Nullable String toJsonPointer(ConstraintViolation<?> violation) {
        List<Path.Node> nodes = new ArrayList<>();
        boolean hasNestedProperty = false;
        for (Path.Node node : violation.getPropertyPath()) {
            if (node.getKind() == ElementKind.METHOD) {
                continue;
            }
            if (node.getKind() == ElementKind.PROPERTY || node.getKind() == ElementKind.CONTAINER_ELEMENT) {
                hasNestedProperty = true;
            }
            nodes.add(node);
        }
        List<String> segments = new ArrayList<>();
        for (Path.Node node : nodes) {
            if (hasNestedProperty && node.getKind() == ElementKind.PARAMETER) {
                continue;
            }
            if (node.isInIterable()) {
                if (node.getIndex() != null) {
                    segments.add(String.valueOf(node.getIndex()));
                } else if (node.getKey() != null) {
                    segments.add(String.valueOf(node.getKey()));
                }
            }
            String name = node.getName();
            if (node.getKind() != ElementKind.CONTAINER_ELEMENT && name != null && !name.isBlank()) {
                segments.add(name);
            }
        }
        return JsonPointers.fromSegments(segments);
    }

    /** Bean Validation default messages name the rule, not the value; anything else is replaced. */
    static String safe(@Nullable String message) {
        return message == null || message.contains("'") || message.contains("\"") ? "Invalid value" : message;
    }

    static String constraintName(DataIntegrityViolationException ex) {
        return ex.getMostSpecificCause() instanceof PSQLException psql && psql.getServerErrorMessage() != null
                ? String.valueOf(psql.getServerErrorMessage().getConstraint())
                : "unknown";
    }
}
