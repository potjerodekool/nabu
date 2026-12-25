package io.github.potjerodekool.nabu.compiler.backend.bytecode;

import java.util.concurrent.atomic.AtomicLong;

/**
 * The numbers in the names of the lambda classes ({@code Main$$Lambda$1}) of one compilation. Every compilation starts again,
 * so that a second build in the same JVM (a daemon, a build tool) names its classes like the first one (#289).
 */
public final class LambdaClassNumbers {

    private final AtomicLong last = new AtomicLong();

    long next() {
        return last.incrementAndGet();
    }
}
