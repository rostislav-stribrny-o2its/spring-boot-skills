// Template (lib-web, package app.lib.web.error): exceptions services throw for an error the API
// declares. Six files; split them when copying.
// A service knows no HTTP: the exceptions name a kind and carry domain Violation entries, only the
// global handler maps them to an HTTP status and Problem type (BACKEND-008).

// ---- ProblemKind.java ----
package app.lib.web.error;

/** What went wrong in domain words; only GlobalProblemHandler turns it into an HTTP status. */
public enum ProblemKind {
    NOT_FOUND,
    RULE_VIOLATION,
    STALE_VERSION,
    NO_ACCESS,
    VALIDATION_FAILED
}

// ---- ProblemException.java ----
package app.lib.web.error;

import app.lib.core.error.Violation;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Domain error with Violation entries (ADR-STACK-00004 points 9, 10, 14): GlobalProblemHandler maps
 * its ProblemKind and vocabulary settings to an HTTP status, type URI, and errors[] body.
 * The detail is a fixed text: never put submitted values, search terms or personal data into it.
 * Thrown by services (not by domain records). Subclasses add properties (e.g. "reason").
 */
public abstract class ProblemException extends RuntimeException {

    private final ProblemKind kind;
    private final @Nullable String code;
    private final List<Violation> violations;

    protected ProblemException(ProblemKind kind, @Nullable String code, String detail) {
        this(kind, code, detail, List.of());
    }

    protected ProblemException(
            ProblemKind kind, @Nullable String code, String detail, List<Violation> violations) {
        super(detail);
        this.kind = kind;
        this.code = code;
        this.violations = violations == null ? List.of() : List.copyOf(violations);
    }

    public ProblemKind kind() {
        return kind;
    }

    public @Nullable String code() {
        return code;
    }

    public List<Violation> violations() {
        return violations;
    }

    public Map<String, Object> properties() {
        return Map.of();
    }
}

// ---- NotFoundException.java ----
package app.lib.web.error;

/** A missing resource or record outside read scope. "what" is a fixed noun, never an ID or search term. */
public class NotFoundException extends ProblemException {
    public NotFoundException(String what) {
        super(ProblemKind.NOT_FOUND, null, what + " not found");
    }
}

// ---- BusinessRuleException.java ----
package app.lib.web.error;

import app.lib.core.error.Violation;
import java.util.List;

/**
 * Violated business rule (409). Carries one or more Violation entries (code, optional field/target,
 * params, debug message). GlobalProblemHandler emits either /problems/<rule-code> (perRuleType=true)
 * or the configured ruleViolationType (e.g. /problems/rule-violation) with rule codes in errors[].
 */
public class BusinessRuleException extends ProblemException {

    public BusinessRuleException(Violation violation) {
        this(violation.code(), List.of(violation), "The operation violates a business rule");
    }

    public BusinessRuleException(String ruleCode, Violation violation, String detail) {
        this(ruleCode, List.of(violation), detail);
    }

    public BusinessRuleException(String ruleCode, List<Violation> violations, String detail) {
        super(ProblemKind.RULE_VIOLATION, ruleCode, detail, violations);
    }

    public BusinessRuleException(List<Violation> violations) {
        super(
                ProblemKind.RULE_VIOLATION,
                violations == null || violations.isEmpty() ? null : violations.getFirst().code(),
                "The operation violates a business rule",
                violations);
    }

    public BusinessRuleException(String code, String detail) {
        this(code, List.of(Violation.of(code)), detail);
    }
}

// ---- StaleVersionException.java ----
package app.lib.web.error;

import app.lib.core.error.EntityRef;
import app.lib.core.error.Violation;
import java.util.List;
import java.util.Map;

/**
 * Optimistic-lock failure raised by a service's expected-version check (ADR-STACK-00004 point 10),
 * naming every stale record via Violation.target. Spring's OptimisticLockingFailureException stays
 * the fallback without targets.
 */
public class StaleVersionException extends ProblemException {

    public StaleVersionException(List<Violation> violations) {
        super(ProblemKind.STALE_VERSION, null, "The record was changed meanwhile; reload it", violations);
    }

    public StaleVersionException(EntityRef target) {
        this(List.of(Violation.forTarget("STALE_VERSION", target, Map.of(), null)));
    }

    public static StaleVersionException forTargets(List<EntityRef> targets) {
        List<Violation> items = targets.stream()
                .map(ref -> Violation.forTarget("STALE_VERSION", ref, Map.of(), null))
                .toList();
        return new StaleVersionException(items);
    }
}

// ---- ValidationFailedException.java ----
package app.lib.web.error;

import app.lib.core.error.Violation;
import java.util.List;
import java.util.Objects;

/**
 * 422 validation-failed, každé porušení se vykreslí v errors[] beze změny (code, field, params). Vyhazuje ji
 * kontrola struktury příkazu (krok 0b) a služba u meze uložené v datech, kterou model API vyjádřit nemůže
 * (např. klíč parametru v ref_parameter_keys; ADR-STACK-00004 bod 9). Nikdy nenahrazuje omezení, které model
 * vyjádřit umí (DB-009).
 */
public class ValidationFailedException extends ProblemException {

    public ValidationFailedException(List<Violation> violations) {
        super(ProblemKind.VALIDATION_FAILED, null, "The request has invalid fields", requireNonEmpty(violations));
    }

    private static List<Violation> requireNonEmpty(List<Violation> violations) {
        Objects.requireNonNull(violations, "violations");
        if (violations.isEmpty()) {
            throw new IllegalArgumentException("violations must not be empty");
        }
        return violations;
    }
}
