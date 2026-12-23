package io.github.potjerodekool.nabu.security.tools;

import java.util.List;
import java.util.regex.Pattern;

/**
 * The data that a tool keeps between runs (the vulnerability database of Dependency-Check) and how it is refreshed. It is <b>not in the installation</b>: it is in a directory of its own,
 * {@code ~/.nabu/tools-data/<id>}, which is not part of the hash of the installation (that hash says the program is the program; the data is what the program learns), is given to a run
 * as {@code {data}} and is only written by {@code nabu security tools update-data}.
 *
 * @param update     the arguments of the update (a command of the tool, with {@code {data}} and, if it needs a key, {@code {key}}); the update is the one step that has the network
 * @param keyEnv     the <b>name</b> of the environment variable that holds the key for {@code {key}}, or null if the update needs none; the value is never in a file, a registry or a message
 * @param maxAgeDays how old the data may be when a run uses it: no data, or older, makes the run INCOMPLETE
 */
public record ToolData(List<String> update, String keyEnv, int maxAgeDays) {

    public static final Pattern ENV_NAME = Pattern.compile("[A-Z][A-Z0-9_]{0,63}");

    public ToolData {
        update = List.copyOf(update);
    }
}
