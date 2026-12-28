package io.github.potjerodekool.nabu.security.report;

import io.github.potjerodekool.nabu.security.SecurityFinding;
import io.github.potjerodekool.nabu.security.SecurityReport;
import io.github.potjerodekool.nabu.security.Severity;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * The findings as SARIF 2.1.0, the format for the results of static analysis (GitHub code scanning reads it). An SBOM is not SARIF: it is
 * another document with another purpose.
 *
 * <p>The mapping: the severity gives the SARIF {@code level} ({@code CRITICAL} and {@code HIGH} are {@code error}, {@code MEDIUM} is
 * {@code warning}, {@code LOW} and {@code INFO} are {@code note}) and the number {@code security-severity} that GitHub sorts on; the
 * fingerprint of the finding is {@code partialFingerprints["nabuFingerprint/v1"]}. What the report says is incomplete is a notification
 * of the tool in the invocation, and then {@code executionSuccessful} is false: a SARIF reader does not take it for a complete run.
 */
public final class SarifReport {

    public static final String SCHEMA = "https://json.schemastore.org/sarif-2.1.0.json";
    public static final String VERSION = "2.1.0";

    private SarifReport() {
    }

    public static String write(final SecurityReport report) {
        final var ruleIds = new LinkedHashSet<String>();
        for (final SecurityFinding f : report.findings()) {
            ruleIds.add(f.ruleId());
        }
        final var rules = new ArrayList<Object>();
        for (final String ruleId : ruleIds) {
            final var rule = new LinkedHashMap<String, Object>();
            rule.put("id", ruleId);
            final var first = report.findings().stream().filter(f -> f.ruleId().equals(ruleId)).findFirst().orElseThrow();
            final var shortDescription = new LinkedHashMap<String, Object>();
            shortDescription.put("text", first.title());
            rule.put("shortDescription", shortDescription);
            rules.add(rule);
        }
        final var ruleList = new ArrayList<>(ruleIds);

        final var results = new ArrayList<Object>();
        for (final SecurityFinding f : report.findings()) {
            results.add(result(f, ruleList.indexOf(f.ruleId())));
        }

        final var driver = new LinkedHashMap<String, Object>();
        driver.put("name", report.toolName());
        driver.put("version", report.toolVersion());
        driver.put("informationUri", "https://github.com/potjerodekool/nabu");
        driver.put("rules", rules);
        final var tool = new LinkedHashMap<String, Object>();
        tool.put("driver", driver);

        final var notifications = new ArrayList<Object>();
        for (final String reason : report.incomplete()) {
            final var message = new LinkedHashMap<String, Object>();
            message.put("text", reason);
            final var n = new LinkedHashMap<String, Object>();
            n.put("level", "error");
            n.put("message", message);
            notifications.add(n);
        }
        final var invocation = new LinkedHashMap<String, Object>();
        invocation.put("executionSuccessful", report.incomplete().isEmpty());
        invocation.put("toolExecutionNotifications", notifications);
        invocation.put("endTimeUtc", report.generatedAt().toString());

        final var run = new LinkedHashMap<String, Object>();
        run.put("tool", tool);
        run.put("invocations", List.of(invocation));
        if (!report.data().isEmpty()) {
            final var runProperties = new LinkedHashMap<String, Object>();
            runProperties.put("nabuData", report.data());
            run.put("properties", runProperties);
        }
        run.put("results", results);

        final var root = new LinkedHashMap<String, Object>();
        root.put("$schema", SCHEMA);
        root.put("version", VERSION);
        root.put("runs", List.of(run));
        return Json.write(root);
    }

    private static LinkedHashMap<String, Object> result(final SecurityFinding f, final int ruleIndex) {
        final var r = new LinkedHashMap<String, Object>();
        r.put("ruleId", f.ruleId());
        r.put("ruleIndex", ruleIndex);
        r.put("level", level(f.severity()));
        final var message = new LinkedHashMap<String, Object>();
        message.put("text", f.description().isEmpty() ? f.title() : f.title() + ": " + f.description());
        r.put("message", message);
        if (f.location() != null) {
            final var artifact = new LinkedHashMap<String, Object>();
            artifact.put("uri", f.location().path());
            final var physical = new LinkedHashMap<String, Object>();
            physical.put("artifactLocation", artifact);
            if (f.location().hasLine()) {
                final var region = new LinkedHashMap<String, Object>();
                region.put("startLine", f.location().line());
                physical.put("region", region);
            }
            final var location = new LinkedHashMap<String, Object>();
            location.put("physicalLocation", physical);
            r.put("locations", List.of(location));
        }
        final var fingerprints = new LinkedHashMap<String, Object>();
        fingerprints.put("nabuFingerprint/v1", f.fingerprint());
        r.put("partialFingerprints", fingerprints);
        final var props = new LinkedHashMap<String, Object>();
        props.put("security-severity", securitySeverity(f.severity()));
        props.put("category", f.category().name());
        props.put("confidence", f.confidence().name());
        props.put("sourceTool", f.sourceTool());
        props.put("status", f.status().name());
        if (f.exploited()) {
            props.put("exploited", true);
        }
        if (f.componentId() != null) {
            props.put("componentId", f.componentId());
        }
        if (f.vulnerabilityId() != null) {
            props.put("vulnerabilityId", f.vulnerabilityId());
        }
        if (f.remediation() != null) {
            props.put("remediation", f.remediation());
        }
        if (!f.references().isEmpty()) {
            props.put("references", f.references());
        }
        r.put("properties", props);
        return r;
    }

    static String level(final Severity severity) {
        return switch (severity) {
            case CRITICAL, HIGH -> "error";
            case MEDIUM -> "warning";
            case LOW, INFO -> "note";
        };
    }

    static String securitySeverity(final Severity severity) {
        return switch (severity) {
            case CRITICAL -> "9.5";
            case HIGH -> "8.0";
            case MEDIUM -> "5.5";
            case LOW -> "3.0";
            case INFO -> "0.0";
        };
    }
}
