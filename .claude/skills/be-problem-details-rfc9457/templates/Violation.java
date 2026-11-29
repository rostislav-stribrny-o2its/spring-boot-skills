// Template (lib-core): single domain Violation shape, RFC 6901 JSON Pointer helper, and the
// per-request identity holder (ADR-STACK-00004 point 14, ADR-STACK-00011 points 1 and 8).
// Four files; split them when copying into lib-core (no web dependency; add org.slf4j:slf4j-api
// to lib-core/pom.xml for MDC in RequestIdentityHolder).

// ---- app/lib/core/error/EntityRef.java ----
package app.lib.core.error;

import org.jspecify.annotations.Nullable;

/**
 * Domain reference to an affected or stale record (maps 1:1 to ApiTypeEntityRef).
 * Keeps lib-core independent of api-model and generated API DTOs.
 */
public record EntityRef(String kind, long id, @Nullable Long version) {

    public EntityRef(String kind, long id) {
        this(kind, id, null);
    }
}

// ---- app/lib/core/error/Violation.java ----
package app.lib.core.error;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;

/**
 * Single violation shape for errors[] (422, 409) and warnings[] (CommandResult, dry-run preview)
 * per ADR-STACK-00004 point 14. Domain services and jobs use this type directly without any third
 * shape; it maps 1:1 to ApiTypeViolation.
 *
 * - code: UPPER_SNAKE_CASE error or rule code;
 * - field: optional RFC 6901 JSON Pointer relative to the request body (e.g. "/items/0/name");
 * - target: optional record reference for bulk rows or stale-version conflicts;
 * - params: string-to-string parameters (never echo search terms or personal data);
 * - message: debug-only text; omitted from JSON on TEST/PROD via withDebugMessage(false).
 */
public record Violation(
        String code,
        @Nullable String field,
        @Nullable EntityRef target,
        Map<String, String> params,
        @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable String message) {

    public Violation {
        Objects.requireNonNull(code, "code must not be null");
        params = params == null ? Map.of() : Map.copyOf(params);
    }

    public static Violation of(String code) {
        return new Violation(code, null, null, Map.of(), null);
    }

    public static Violation of(String code, Map<String, String> params) {
        return new Violation(code, null, null, params, null);
    }

    public static Violation forField(
            String code, @Nullable String field, Map<String, String> params, @Nullable String message) {
        return new Violation(code, field, null, params, message);
    }

    public static Violation forTarget(
            String code, @Nullable EntityRef target, Map<String, String> params, @Nullable String message) {
        return new Violation(code, null, target, params, message);
    }

    /** Strips the debug message when debug text exposure is disabled (TEST/PROD). */
    public Violation withDebugMessage(boolean includeDebugMessage) {
        return includeDebugMessage ? this : new Violation(code, field, target, params, null);
    }

    /** Formats a list of values for a single params entry: sorted ascending, comma-separated, no spaces. */
    public static String formatList(Collection<String> items) {
        if (items == null || items.isEmpty()) {
            return "";
        }
        return items.stream().sorted().collect(Collectors.joining(","));
    }

    public static List<Violation> sanitizeAll(List<Violation> violations, boolean includeDebugMessage) {
        if (violations == null || violations.isEmpty()) {
            return List.of();
        }
        return violations.stream().map(v -> v.withDebugMessage(includeDebugMessage)).toList();
    }
}

// ---- app/lib/core/error/JsonPointers.java ----
package app.lib.core.error;

import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;

/** Converts Bean Validation property paths (e.g. "items[0].name") to RFC 6901 JSON Pointers ("/items/0/name"). */
public final class JsonPointers {

    private JsonPointers() {}

    public static @Nullable String fromPropertyPath(@Nullable String propertyPath) {
        if (propertyPath == null || propertyPath.isBlank()) {
            return null;
        }
        if (propertyPath.startsWith("/")) {
            return propertyPath;
        }
        List<String> segments = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (int i = 0; i < propertyPath.length(); i++) {
            char ch = propertyPath.charAt(i);
            if (ch == '.' || ch == '[') {
                flushSegment(current, segments);
            } else if (ch == ']') {
                flushSegment(current, segments);
            } else {
                current.append(ch);
            }
        }
        flushSegment(current, segments);
        return segments.isEmpty() ? null : fromSegments(segments);
    }

    public static @Nullable String fromSegments(List<String> segments) {
        if (segments == null || segments.isEmpty()) {
            return null;
        }
        StringBuilder pointer = new StringBuilder();
        for (String segment : segments) {
            pointer.append('/').append(escapeToken(segment));
        }
        return pointer.toString();
    }

    private static void flushSegment(StringBuilder current, List<String> segments) {
        if (!current.isEmpty()) {
            segments.add(current.toString());
            current.setLength(0);
        }
    }

    /** RFC 6901 section 3: escape '~' as '~0' before '/' as '~1'. */
    private static String escapeToken(String token) {
        return token.replace("~", "~0").replace("/", "~1");
    }
}

// ---- app/lib/core/context/RequestIdentityHolder.java ----
package app.lib.core.context;

import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.slf4j.MDC;

/**
 * Single holder for the current request or job-run identity (requestId, UUID format) per ADR-STACK-00011.
 * Initialized by the backend at request/job start; updated with the client's meta.requestId only after
 * strict UUID format validation so invalid input cannot inject log fields or reject a call.
 * GlobalProblemHandler, the access log line, audit records, outbox events, and CommandResult all read here.
 */
public final class RequestIdentityHolder {

    public static final String MDC_KEY = "requestId";
    private static final Pattern STRICT_UUID =
            Pattern.compile("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");
    private static final ThreadLocal<@Nullable String> HOLDER = new ThreadLocal<>();

    private RequestIdentityHolder() {}

    /** Generates and binds a fresh backend UUID at the start of a request or scheduled job run. */
    public static String initGenerated() {
        String id = UUID.randomUUID().toString();
        HOLDER.set(id);
        MDC.put(MDC_KEY, id);
        return id;
    }

    /**
     * Replaces the current requestId only if {@code raw} is a valid canonical UUID (ADR-STACK-00011 points 1, 8).
     * Invalid or missing values leave the backend-generated requestId active.
     */
    public static String acceptClientRequestId(@Nullable String raw) {
        String validated = normalizeUuid(raw);
        if (validated != null) {
            HOLDER.set(validated);
            MDC.put(MDC_KEY, validated);
            return validated;
        }
        return current();
    }

    /** Returns the active requestId, initializing a generated UUID if none was bound yet. */
    public static String current() {
        String existing = HOLDER.get();
        return existing != null ? existing : initGenerated();
    }

    public static boolean isValidUuid(@Nullable String raw) {
        return normalizeUuid(raw) != null;
    }

    public static void clear() {
        HOLDER.remove();
        MDC.remove(MDC_KEY);
    }

    /** Executes work (e.g. a queued item or async job) with the supplied UUID or a fresh generated one. */
    public static void runWith(@Nullable String requestId, Runnable action) {
        callWith(requestId, () -> {
            action.run();
            return null;
        });
    }

    public static <T> T callWith(@Nullable String requestId, Supplier<T> action) {
        String previous = HOLDER.get();
        String bound = normalizeUuid(requestId);
        if (bound != null) {
            HOLDER.set(bound);
            MDC.put(MDC_KEY, bound);
        } else {
            initGenerated();
        }
        try {
            return action.get();
        } finally {
            if (previous != null) {
                HOLDER.set(previous);
                MDC.put(MDC_KEY, previous);
            } else {
                clear();
            }
        }
    }

    private static @Nullable String normalizeUuid(@Nullable String raw) {
        if (raw == null || !STRICT_UUID.matcher(raw).matches()) {
            return null;
        }
        return UUID.fromString(raw).toString();
    }
}
