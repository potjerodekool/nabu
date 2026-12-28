package io.github.potjerodekool.nabu.build.resolve;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** What one pom file says, as written: nothing is inherited or interpolated yet. */
record RawPom(String groupId, String artifactId, String version, String packaging, Parent parent,
              Map<String, String> properties, List<Dependency> management, List<Dependency> dependencies,
              boolean profilesWithDependencies, List<License> licenses, String organization) {

    record Parent(String groupId, String artifactId, String version) {
    }

    record Dependency(String groupId, String artifactId, String version, String scope, String type, String classifier,
                      boolean optional, List<Exclusion> exclusions) {
    }

    static RawPom read(final Path file) throws IOException {
        final Document document = parse(file);
        final Element project = document.getDocumentElement();
        if (!"project".equals(project.getTagName())) {
            throw new IOException(file.getFileName() + " is not a pom: the root element is <" + project.getTagName() + ">");
        }

        Parent parent = null;
        final Element parentElement = child(project, "parent");
        if (parentElement != null) {
            parent = new Parent(text(parentElement, "groupId"), text(parentElement, "artifactId"), text(parentElement, "version"));
        }

        final Map<String, String> properties = new LinkedHashMap<>();
        final Element propertiesElement = child(project, "properties");
        if (propertiesElement != null) {
            for (final Element property : children(propertiesElement)) {
                properties.put(property.getTagName(), property.getTextContent().strip());
            }
        }

        final Element managementElement = child(project, "dependencyManagement");
        final List<Dependency> management = managementElement == null ? List.of()
                : dependencies(child(managementElement, "dependencies"));

        boolean profiles = false;
        final Element profilesElement = child(project, "profiles");
        if (profilesElement != null) {
            for (final Element profile : children(profilesElement)) {
                if (child(profile, "dependencies") != null || child(profile, "dependencyManagement") != null) {
                    profiles = true;
                }
            }
        }

        return new RawPom(text(project, "groupId"), text(project, "artifactId"), text(project, "version"),
                text(project, "packaging"), parent, properties, management, dependencies(child(project, "dependencies")), profiles,
                licenses(child(project, "licenses")), text(child(project, "organization"), "name"));
    }

    private static List<License> licenses(final Element element) {
        final List<License> result = new ArrayList<>();
        if (element != null) {
            for (final Element license : children(element)) {
                final String name = text(license, "name");
                final String url = text(license, "url");
                if ("license".equals(license.getTagName()) && (name != null || url != null)) {
                    result.add(new License(name, url));
                }
            }
        }
        return result;
    }

    private static List<Dependency> dependencies(final Element element) {
        final List<Dependency> result = new ArrayList<>();
        if (element == null) {
            return result;
        }
        for (final Element dependency : children(element)) {
            if (!"dependency".equals(dependency.getTagName())) {
                continue;
            }
            final List<Exclusion> exclusions = new ArrayList<>();
            final Element exclusionsElement = child(dependency, "exclusions");
            if (exclusionsElement != null) {
                for (final Element exclusion : children(exclusionsElement)) {
                    exclusions.add(new Exclusion(text(exclusion, "groupId"), text(exclusion, "artifactId")));
                }
            }
            result.add(new Dependency(text(dependency, "groupId"), text(dependency, "artifactId"), text(dependency, "version"),
                    text(dependency, "scope"), text(dependency, "type"), text(dependency, "classifier"),
                    "true".equalsIgnoreCase(text(dependency, "optional")), List.copyOf(exclusions)));
        }
        return result;
    }

    /** A pom is XML from outside: no doctype, no external entities. */
    static Document parse(final Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            final DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            return factory.newDocumentBuilder().parse(in);
        } catch (final IOException e) {
            throw e;
        } catch (final Exception e) {
            throw new IOException(file.getFileName() + " is not valid XML: " + e.getMessage(), e);
        }
    }

    private static Element child(final Element parent, final String name) {
        if (parent == null) {
            return null;
        }
        for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element element && element.getTagName().equals(name)) {
                return element;
            }
        }
        return null;
    }

    private static List<Element> children(final Element parent) {
        final List<Element> result = new ArrayList<>();
        for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element element) {
                result.add(element);
            }
        }
        return result;
    }

    private static String text(final Element parent, final String name) {
        if (parent == null) {
            return null;
        }
        final Element element = child(parent, name);
        if (element == null) {
            return null;
        }
        final String text = element.getTextContent().strip();
        return text.isEmpty() ? null : text;
    }
}
