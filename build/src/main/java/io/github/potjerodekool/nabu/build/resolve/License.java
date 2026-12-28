package io.github.potjerodekool.nabu.build.resolve;

/** A license as a pom names it: the name, the url, or both (one of them may be null). */
public record License(String name, String url) {
}
