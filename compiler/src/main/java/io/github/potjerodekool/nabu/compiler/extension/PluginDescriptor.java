package io.github.potjerodekool.nabu.compiler.extension;

import org.xml.sax.Attributes;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

import javax.xml.XMLConstants;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.parsers.SAXParserFactory;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * What a {@code plugin.xml} says: the id of the plugin, its version and its extensions (the elements directly in {@code <extensions>},
 * with their attributes).
 *
 * <pre>
 * &lt;plugin&gt;
 *     &lt;id&gt;io.github.potjerodekool.nabu.plugin.jpa&lt;/id&gt;
 *     &lt;version&gt;0.0.1&lt;/version&gt;
 *     &lt;extensions&gt;
 *         &lt;code-transformer implementationClass="..."/&gt;
 *     &lt;/extensions&gt;
 * &lt;/plugin&gt;
 * </pre>
 *
 * @param id         the text of {@code <id>}, without the white space around it
 * @param version    the text of {@code <version>}, null when there is none
 * @param extensions the extensions, in the order of the file
 */
record PluginDescriptor(String id, String version, List<Extension> extensions) {

    /**
     * @param name       the name of the element, for example {@code code-transformer}
     * @param attributes its attributes
     */
    record Extension(String name, Map<String, String> attributes) {
    }

    /**
     * Reads a {@code plugin.xml}. A plugin.xml can come from a downloaded jar, so a DOCTYPE (and with it every external entity) is refused.
     *
     * @throws PluginException when the file is not well formed or has no id
     */
    static PluginDescriptor parse(final InputStream in, final String source) {
        final var handler = new Handler();
        try {
            final var factory = SAXParserFactory.newInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.newSAXParser().parse(in, handler);
        } catch (final SAXException | IOException e) {
            throw new PluginException(source + ": plugin.xml cannot be read: " + e.getMessage(), e);
        } catch (final ParserConfigurationException e) {
            throw new IllegalStateException(e);
        }
        final var id = handler.id.toString().strip();
        if (id.isEmpty()) {
            throw new PluginException(source + ": plugin.xml has no <id>");
        }
        final var version = handler.version.toString().strip();
        return new PluginDescriptor(id, version.isEmpty() ? null : version, List.copyOf(handler.extensions));
    }

    private static final class Handler extends DefaultHandler {

        private final StringBuilder id = new StringBuilder();
        private final StringBuilder version = new StringBuilder();
        private final List<Extension> extensions = new ArrayList<>();
        /** The elements from the root to the current one. */
        private final List<String> path = new ArrayList<>();
        private StringBuilder text;

        @Override
        public void startElement(final String uri, final String localName, final String qName, final Attributes attributes) {
            path.add(qName);
            text = null;
            if (path.size() == 2) {
                if ("id".equals(qName)) {
                    text = id;
                } else if ("version".equals(qName)) {
                    text = version;
                }
            } else if (path.size() == 3 && "extensions".equals(path.get(1))) {
                final var map = new HashMap<String, String>(attributes.getLength());
                for (int i = 0; i < attributes.getLength(); i++) {
                    map.put(attributes.getQName(i), attributes.getValue(i));
                }
                extensions.add(new Extension(qName, Map.copyOf(map)));
            }
        }

        @Override
        public void characters(final char[] ch, final int start, final int length) {
            if (text != null) {
                text.append(ch, start, length);
            }
        }

        @Override
        public void endElement(final String uri, final String localName, final String qName) {
            path.removeLast();
            text = null;
        }
    }
}
