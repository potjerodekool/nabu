package io.github.potjerodekool.nabu.security.policy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Where the files of the layers are, and reading all of them.
 *
 * <ul>
 *   <li>the organization policy: the file named by the environment variable {@code NABU_SECURITY_POLICY}, else {@code
 *       ~/.nabu/org-policy.toml}; it has {@code [security]} only and {@code format = 1};</li>
 *   <li>the project policy: the {@code [security]} table of {@code project.toml} in the project directory;</li>
 *   <li>the developer's preferences: {@code ~/.nabu/security.toml}, in the same form as the organization file.</li>
 * </ul>
 *
 * A file that does not exist is not a layer. How an organization policy comes onto the machine (a Git repository, a download that
 * is checked against a hash) is not part of this class: it reads a file.
 */
public final class PolicyFiles {

    public static final String ORGANIZATION_ENV = "NABU_SECURITY_POLICY";

    private PolicyFiles() {
    }

    public static EffectivePolicy load(final Path projectDirectory, final Path nabuHome, final Map<String, String> environment) {
        return PolicyResolver.resolve(layers(projectDirectory, nabuHome, environment));
    }

    public static List<PolicyLayer> layers(final Path projectDirectory, final Path nabuHome, final Map<String, String> environment) {
        final var layers = new ArrayList<PolicyLayer>();
        final var fromEnvironment = environment.get(ORGANIZATION_ENV);
        final var organization = fromEnvironment != null && !fromEnvironment.isBlank()
                ? Path.of(fromEnvironment) : nabuHome.resolve("org-policy.toml");
        if (fromEnvironment != null && !fromEnvironment.isBlank() && !Files.exists(organization)) {
            throw new PolicyException(organization, "does not exist (named by " + ORGANIZATION_ENV + ")");
        }
        if (Files.exists(organization)) {
            layers.add(PolicyParser.parse(LayerKind.ORGANIZATION, organization, true));
        }
        final var project = projectDirectory.resolve("project.toml");
        if (Files.exists(project)) {
            final var layer = PolicyParser.parse(LayerKind.PROJECT, project, false);
            if (!layer.values().isEmpty() || !layer.exemptions().isEmpty() || !layer.signatureExemptions().isEmpty() || !layer.keyPins().isEmpty()) {
                layers.add(layer);
            }
        }
        final var developer = nabuHome.resolve("security.toml");
        if (Files.exists(developer)) {
            layers.add(PolicyParser.parse(LayerKind.DEVELOPER, developer, true));
        }
        return layers;
    }
}
