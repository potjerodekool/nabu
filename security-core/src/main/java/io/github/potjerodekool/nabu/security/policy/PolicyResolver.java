package io.github.potjerodekool.nabu.security.policy;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Puts the layers together. The order is fixed: Nabu's defaults, then the organization, the project and the developer. The defaults
 * can be changed by any layer. <b>What a layer has set is a floor for the layers below it</b>: a project can add checks, block more and
 * shorten limits, and cannot switch off, block less or lengthen what the organization set; the same holds for the developer against
 * the project. Where a value would be weaker, resolving fails with an error that names both values and both files.
 */
public final class PolicyResolver {

    private static final Origin DEFAULTS = new Origin("Nabu defaults", null, 0);

    private PolicyResolver() {
    }

    /** @param layers the layers that exist, from the organization to the developer (each kind at most once, in this order) */
    public static EffectivePolicy resolve(final List<PolicyLayer> layers) {
        final var values = new LinkedHashMap<String, Object>(Settings.defaults());
        final var origins = new HashMap<String, Origin>();
        for (final var key : values.keySet()) {
            origins.put(key, DEFAULTS);
        }
        final Set<String> floors = new HashSet<>();
        final var exemptions = new ArrayList<EffectivePolicy.SourcedExemption>();
        final var signatureExemptions = new ArrayList<EffectivePolicy.SourcedSignatureExemption>();
        final var keyPins = new ArrayList<EffectivePolicy.SourcedKeyPin>();

        LayerKind previous = null;
        for (final var layer : layers) {
            if (previous != null && layer.kind().ordinal() <= previous.ordinal()) {
                throw new PolicyException(layer.file(), "the layers must come in the order organization, project, developer, each once"
                        + " (" + layer.name() + " after " + previous + ")");
            }
            previous = layer.kind();
            if (layer.kind() == LayerKind.DEVELOPER && (!layer.exemptions().isEmpty() || !layer.signatureExemptions().isEmpty())) {
                throw new PolicyException(layer.file(), layer.name() + " may not have exceptions: they would relax the gates of the project"
                        + " (put them in the project policy, where they are reviewed)");
            }
            if (layer.kind() == LayerKind.DEVELOPER && !layer.keyPins().isEmpty()) {
                throw new PolicyException(layer.file(), layer.name() + " may not pin keys: that is a decision about what to trust, and it belongs in the organization or project policy, where it is reviewed");
            }
            for (final var entry : layer.values().entrySet()) {
                final var key = entry.getKey();
                final var setting = Settings.find(key);
                if (floors.contains(key) && !Settings.atLeastAsStrict(setting, entry.getValue(), values.get(key))) {
                    throw new PolicyException(layer.file(), at(layer, key) + "security." + key + " = " + Settings.show(entry.getValue())
                            + " is weaker than " + Settings.show(values.get(key)) + " from " + origins.get(key)
                            + ": a lower layer may add requirements and make them stricter, not relax them");
                }
                values.put(key, entry.getValue());
                origins.put(key, layer.origin(key));
                floors.add(key);
            }
            for (int i = 0; i < layer.exemptions().size(); i++) {
                exemptions.add(new EffectivePolicy.SourcedExemption(layer.exemptions().get(i), layer.origin("exceptions[" + i + "]")));
            }
            for (int i = 0; i < layer.signatureExemptions().size(); i++) {
                signatureExemptions.add(new EffectivePolicy.SourcedSignatureExemption(layer.signatureExemptions().get(i), layer.origin("signature-exceptions[" + i + "]")));
            }
            for (int i = 0; i < layer.keyPins().size(); i++) {
                keyPins.add(new EffectivePolicy.SourcedKeyPin(layer.keyPins().get(i), layer.origin("signature-keys[" + i + "]")));
            }
        }
        return new EffectivePolicy(values, origins, exemptions, signatureExemptions, keyPins);
    }

    private static String at(final PolicyLayer layer, final String key) {
        final int line = layer.lines().getOrDefault(key, 0);
        return line > 0 ? "line " + line + ": " : "";
    }
}
