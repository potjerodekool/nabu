package io.github.potjerodekool.nabu.build;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.JarFile;

/**
 * Whether the plugins of a module are all for Nabu Secure: then the compiler does not get them, and a module of Java sources stays one for javac.
 */
final class SecurityOnly {

    private SecurityOnly() {
    }

    /** True when every plugin among the jars brings tools or readers for Nabu Secure, and none an extension of the compiler. */
    static boolean all(final List<Path> jars) {
        boolean any = false;
        for (final Path file : jars) {
            try (var jar = new JarFile(file.toFile())) {
                final var descriptor = jar.getEntry("plugin.xml");
                if (descriptor == null) {
                    continue;
                }
                boolean security = jar.getEntry("security-tool.toml") != null;
                final var factory = DocumentBuilderFactory.newInstance();
                factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
                try (var in = jar.getInputStream(descriptor)) {
                    final var elements = factory.newDocumentBuilder().parse(in).getDocumentElement().getElementsByTagName("extensions");
                    for (int i = 0; i < elements.getLength(); i++) {
                        for (var node = elements.item(i).getFirstChild(); node != null; node = node.getNextSibling()) {
                            if (node.getNodeType() != org.w3c.dom.Node.ELEMENT_NODE) {
                                continue;
                            }
                            if (!node.getNodeName().startsWith("security-")) {
                                return false;
                            }
                            security = true;
                        }
                    }
                }
                if (!security) {
                    return false;
                }
                any = true;
            } catch (final IOException | javax.xml.parsers.ParserConfigurationException | org.xml.sax.SAXException e) {
                // the compiler says what is wrong with it
                return false;
            }
        }
        return any;
    }
}
