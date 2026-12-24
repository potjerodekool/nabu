package io.github.potjerodekool.nabu.security.policy;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * One file of configuration, read and checked.
 *
 * @param kind       the layer
 * @param file       the file
 * @param values     the settings of the file, by key without the {@code security.} prefix (a value of the type of its setting)
 * @param lines      the line of each key in the file (the key of a setting, or {@code exceptions[n]} for the n-th exception)
 * @param exemptions the exceptions of the file, in the order of the file
 * @param signatureExemptions the exceptions to {@code dependencies.require-signature} (line key {@code signature-exceptions[n]})
 * @param keyPins the keys that the file pins for groups (line key {@code signature-keys[n]})
 */
public record PolicyLayer(LayerKind kind, Path file, Map<String, Object> values, Map<String, Integer> lines, List<Exemption> exemptions,
                          List<SignatureExemption> signatureExemptions, List<KeyPin> keyPins) {

    public PolicyLayer {
        values = Map.copyOf(values);
        lines = Map.copyOf(lines);
        exemptions = List.copyOf(exemptions);
        signatureExemptions = List.copyOf(signatureExemptions);
        keyPins = List.copyOf(keyPins);
    }

    public PolicyLayer(final LayerKind kind, final Path file, final Map<String, Object> values, final Map<String, Integer> lines, final List<Exemption> exemptions,
                       final List<SignatureExemption> signatureExemptions) {
        this(kind, file, values, lines, exemptions, signatureExemptions, List.of());
    }

    public PolicyLayer(final LayerKind kind, final Path file, final Map<String, Object> values, final Map<String, Integer> lines,
                       final List<Exemption> exemptions) {
        this(kind, file, values, lines, exemptions, List.of());
    }

    /** The name of the layer in messages. */
    public String name() {
        return switch (kind) {
            case ORGANIZATION -> "organization policy";
            case PROJECT -> "project policy";
            case DEVELOPER -> "developer preferences";
        };
    }

    Origin origin(final String key) {
        return new Origin(name(), file, lines.getOrDefault(key, 0));
    }
}
