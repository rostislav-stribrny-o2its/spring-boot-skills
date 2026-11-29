// Template (lib-web): single replaceable place for Problem type slugs, extension member names,
// debug-message flag, constraint/integrity mappers, 403 audit hook, access-log attributes, and
// request-identity servlet filter + body advice.
// Seven top-level types in package app.lib.web.error; split them when copying into lib-web.

// ---- app/lib/web/error/ProblemVocabulary.java ----
package app.lib.web.error;

import java.net.URI;
import java.util.Locale;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Single replaceable source of Problem Details type slugs, member names, and behavior flags
 * (ADR-STACK-00004 point 9, ADR-STACK-00011 point 6).
 *
 * Defaults match the stack skill; override via {@code app.problem.*} properties or a {@code @Bean}
 * from the application's design (e.g. {@code docs/design/backend/api-rules.md}).
 */
@ConfigurationProperties("app.problem")
public record ProblemVocabulary(
        String typePrefix,
        String badRequestType,
        String validationType,
        String staleVersionType,
        String ruleViolationType,
        Boolean perRuleType,
        String integrityViolationType,
        String noAccessType,
        String accessDeniedType,
        String notFoundType,
        String internalErrorType,
        String traceIdMember,
        String requestIdMember,
        Boolean includeDebugMessage) {

    public ProblemVocabulary {
        typePrefix = nonBlankOr(typePrefix, "/problems/");
        badRequestType = nonBlankOr(badRequestType, "bad-request");
        validationType = nonBlankOr(validationType, "validation");
        staleVersionType = nonBlankOr(staleVersionType, "stale-version");
        ruleViolationType = nonBlankOr(ruleViolationType, "rule-violation");
        perRuleType = perRuleType != null ? perRuleType : Boolean.TRUE;
        integrityViolationType = nonBlankOr(integrityViolationType, "integrity-violation");
        noAccessType = nonBlankOr(noAccessType, "no-access");
        accessDeniedType = nonBlankOr(accessDeniedType, "access-denied");
        notFoundType = nonBlankOr(notFoundType, "not-found");
        internalErrorType = nonBlankOr(internalErrorType, "internal-error");
        traceIdMember = nonBlankOr(traceIdMember, "traceId");
        requestIdMember = nonBlankOr(requestIdMember, "requestId");
        includeDebugMessage = includeDebugMessage != null ? includeDebugMessage : Boolean.FALSE;
    }

    public static ProblemVocabulary defaults() {
        return new ProblemVocabulary(
                "/problems/",
                "bad-request",
                "validation",
                "stale-version",
                "rule-violation",
                Boolean.TRUE,
                "integrity-violation",
                "no-access",
                "access-denied",
                "not-found",
                "internal-error",
                "traceId",
                "requestId",
                Boolean.FALSE);
    }

    public boolean usePerRuleType() {
        return Boolean.TRUE.equals(perRuleType);
    }

    public boolean debugMessageEnabled() {
        return Boolean.TRUE.equals(includeDebugMessage);
    }

    public URI typeUri(String slug) {
        return URI.create(typePrefix + slug);
    }

    /** Converts an UPPER_SNAKE_CASE rule code to a kebab-case type slug when perRuleType is true. */
    public static String toTypeSlug(String code) {
        return code.trim().toLowerCase(Locale.ROOT).replace('_', '-');
    }

    private static String nonBlankOr(@Nullable String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }
}

// ---- app/lib/web/error/ConstraintCodeMapper.java ----
package app.lib.web.error;

import java.util.Locale;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Replaceable map from Bean Validation constraint names (e.g. "NotNull", "Size") to API violation
 * codes in UPPER_SNAKE_CASE. Applications register a bean mapping to their own field error codes.
 */
@FunctionalInterface
public interface ConstraintCodeMapper {

    String map(@Nullable String constraintName);

    /** Stack default: "NotNull" -> "NOT_NULL", null -> "INVALID". */
    static ConstraintCodeMapper upperSnakeCase() {
        return constraint -> constraint == null || constraint.isBlank()
                ? "INVALID"
                : constraint.replaceAll("([a-z0-9])([A-Z])", "$1_$2").toUpperCase(Locale.ROOT);
    }

    /** Maps known constraints via {@code overrides} and falls back to UPPER_SNAKE_CASE for anything else. */
    static ConstraintCodeMapper withOverrides(Map<String, String> overrides) {
        ConstraintCodeMapper fallback = upperSnakeCase();
        Map<String, String> copy = Map.copyOf(overrides);
        return constraint -> {
            if (constraint != null && copy.containsKey(constraint)) {
                return copy.get(constraint);
            }
            return fallback.map(constraint);
        };
    }
}

// ---- app/lib/web/error/IntegrityViolationMapper.java ----
package app.lib.web.error;

import app.lib.core.error.Violation;
import java.util.Map;
import java.util.Optional;

/**
 * Replaceable map from PostgreSQL constraint names to domain Violation entries.
 * Unmapped constraints fall back to the generic integrity-violation 409 response.
 */
@FunctionalInterface
public interface IntegrityViolationMapper {

    Optional<Violation> map(String constraintName);

    static IntegrityViolationMapper none() {
        return constraintName -> Optional.empty();
    }

    static IntegrityViolationMapper fromMap(Map<String, String> constraintToRuleCode) {
        Map<String, String> copy = Map.copyOf(constraintToRuleCode);
        return constraintName -> Optional.ofNullable(copy.get(constraintName)).map(Violation::of);
    }
}

// ---- app/lib/web/error/AccessDeniedAuditHook.java ----
package app.lib.web.error;

import org.jspecify.annotations.Nullable;

/**
 * Hook invoked by GlobalProblemHandler on every 403 denial (AccessDeniedException and NoAccessException),
 * including in dry-run previews (ADR-STACK-00012 points 1 and 2).
 *
 * The application's audit module registers a bean implementing this hook annotated with
 * {@code @Transactional(propagation = Propagation.REQUIRES_NEW)} so every 403 is persisted in its own
 * transaction even when the outer unit of work rolls back or runs in preview mode.
 */
@FunctionalInterface
public interface AccessDeniedAuditHook {

    void recordDenied(DeniedAccessEvent event);

    static AccessDeniedAuditHook noOp() {
        return event -> {};
    }

    record DeniedAccessEvent(
            String problemType,
            @Nullable String reason,
            String requestId,
            @Nullable String traceId,
            String method,
            String path) {}
}

// ---- app/lib/web/error/AccessLogAttributes.java ----
package app.lib.web.error;

import app.lib.core.error.Violation;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Request attributes through which GlobalProblemHandler passes the Problem type and violation codes
 * (never params or input values) to the HTTP access-log filter (ADR-STACK-00012 point 6).
 */
public final class AccessLogAttributes {

    public static final String PROBLEM_TYPE = "app.access.problemType";
    public static final String VIOLATION_CODES = "app.access.violationCodes";

    private AccessLogAttributes() {}

    public static void recordOutcome(
            @Nullable HttpServletRequest request, String problemType, List<Violation> violations) {
        if (request == null) {
            return;
        }
        request.setAttribute(PROBLEM_TYPE, problemType);
        List<String> codes = violations == null || violations.isEmpty()
                ? List.of()
                : violations.stream().map(Violation::code).distinct().toList();
        request.setAttribute(VIOLATION_CODES, codes);
    }
}

// ---- app/lib/web/error/RequestIdentityFilter.java ----
package app.lib.web.error;

import app.lib.core.context.RequestIdentityHolder;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Initializes RequestIdentityHolder at request entry (after CorrelationIdFilter and before the
 * security filter chain) and clears it when the request finishes. Filter-chain 403 denials and
 * unreadable bodies therefore always have a backend-generated requestId ready (ADR-STACK-00011).
 */
public class RequestIdentityFilter extends OncePerRequestFilter {

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        RequestIdentityHolder.initGenerated();
        try {
            filterChain.doFilter(request, response);
        } finally {
            RequestIdentityHolder.clear();
        }
    }
}

// ---- app/lib/web/error/RequestIdentityBodyAdvice.java ----
package app.lib.web.error;

import app.lib.core.context.RequestIdentityHolder;
import java.lang.reflect.Method;
import java.lang.reflect.Type;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter;

/**
 * Accepts the client's {@code meta.requestId} right after body deserialization — before {@code @Valid}
 * runs — so 422 validation errors and 409 conflicts keep the validated client requestId while
 * unreadable JSON or invalid UUIDs keep the backend-generated identity (ADR-STACK-00011 points 1, 8).
 */
@RestControllerAdvice
public class RequestIdentityBodyAdvice extends RequestBodyAdviceAdapter {

    @FunctionalInterface
    public interface RequestIdExtractor {
        @Nullable String extract(Object body);
    }

    private final RequestIdExtractor extractor;

    public RequestIdentityBodyAdvice() {
        this.extractor = RequestIdentityBodyAdvice::reflectiveExtract;
    }

    @Autowired
    public RequestIdentityBodyAdvice(ObjectProvider<RequestIdExtractor> extractorProvider) {
        this.extractor = extractorProvider.getIfAvailable(() -> RequestIdentityBodyAdvice::reflectiveExtract);
    }

    @Override
    public boolean supports(
            MethodParameter methodParameter, Type targetType, Class<? extends HttpMessageConverter<?>> converterType) {
        return true;
    }

    @Override
    public Object afterBodyRead(
            Object body,
            HttpInputMessage inputMessage,
            MethodParameter parameter,
            Type targetType,
            Class<? extends HttpMessageConverter<?>> converterType) {
        RequestIdentityHolder.acceptClientRequestId(extractor.extract(body));
        return body;
    }

    private static @Nullable String reflectiveExtract(Object body) {
        Object meta = invokeZeroArg(body, "getMeta");
        if (meta == null) {
            meta = invokeZeroArg(body, "meta");
        }
        if (meta == null) {
            return null;
        }
        Object rawId = invokeZeroArg(meta, "getRequestId");
        if (rawId == null) {
            rawId = invokeZeroArg(meta, "requestId");
        }
        return rawId instanceof String s ? s : null;
    }

    private static @Nullable Object invokeZeroArg(Object target, String methodName) {
        try {
            Method method = target.getClass().getMethod(methodName);
            return method.invoke(target);
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }
}
