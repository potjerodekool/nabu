package io.github.potjerodekool.nabu.compiler.extension;

/** A plugin that cannot be loaded: its jar cannot be read, its plugin.xml is wrong, or a class of it is missing. */
public class PluginException extends RuntimeException {

    public PluginException(final String message) {
        super(message);
    }

    public PluginException(final String message, final Throwable cause) {
        super(message, cause);
    }
}
