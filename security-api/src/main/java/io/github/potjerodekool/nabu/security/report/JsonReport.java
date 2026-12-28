package io.github.potjerodekool.nabu.security.report;

import io.github.potjerodekool.nabu.security.GateResult;
import io.github.potjerodekool.nabu.security.SecurityFinding;
import io.github.potjerodekool.nabu.security.SecurityReport;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The report in Nabu's own JSON format ({@code "format": "nabu-security-report/1"}). It has everything: all fields of the findings, the
 * gates and what is incomplete. The outcome is in the report, so that a reader does not have to work it out.
 */
public final class JsonReport {

    public static final String FORMAT = "nabu-security-report/1";

    private JsonReport() {
    }

    public static String write(final SecurityReport report) {
        final var root = new LinkedHashMap<String, Object>();
        root.put("format", FORMAT);
        final var tool = new LinkedHashMap<String, Object>();
        tool.put("name", report.toolName());
        tool.put("version", report.toolVersion());
        root.put("tool", tool);
        root.put("generatedAt", report.generatedAt().toString());
        root.put("outcome", report.outcome().name());
        root.put("incomplete", report.incomplete());
        root.put("data", report.data());
        final var gates = new ArrayList<Object>();
        for (final GateResult gate : report.gates()) {
            final var g = new LinkedHashMap<String, Object>();
            g.put("phase", gate.phase().name());
            g.put("outcome", gate.outcome().name());
            g.put("reasons", gate.reasons());
            gates.add(g);
        }
        root.put("gates", gates);
        final var findings = new ArrayList<Object>();
        for (final SecurityFinding f : report.findings()) {
            findings.add(finding(f));
        }
        root.put("findings", findings);
        return Json.write(root);
    }

    static Map<String, Object> finding(final SecurityFinding f) {
        final var m = new LinkedHashMap<String, Object>();
        m.put("id", f.id());
        m.put("ruleId", f.ruleId());
        m.put("category", f.category().name());
        m.put("severity", f.severity().name());
        m.put("confidence", f.confidence().name());
        m.put("title", f.title());
        m.put("description", f.description());
        if (f.location() != null) {
            final var l = new LinkedHashMap<String, Object>();
            l.put("path", f.location().path());
            if (f.location().hasLine()) {
                l.put("line", f.location().line());
            }
            m.put("location", l);
        }
        m.put("componentId", f.componentId());
        m.put("vulnerabilityId", f.vulnerabilityId());
        m.put("sourceTool", f.sourceTool());
        m.put("fingerprint", f.fingerprint());
        m.put("references", List.copyOf(f.references()));
        m.put("status", f.status().name());
        if (f.exploited()) {
            m.put("exploited", true);
        }
        m.put("remediation", f.remediation());
        m.put("originalResult", f.originalResult());
        return m;
    }
}
