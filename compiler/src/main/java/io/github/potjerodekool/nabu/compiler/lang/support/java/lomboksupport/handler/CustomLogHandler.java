package io.github.potjerodekool.nabu.compiler.lang.support.java.lomboksupport.handler;

import io.github.potjerodekool.nabu.compiler.ast.symbol.impl.ClassSymbol;
import io.github.potjerodekool.nabu.compiler.lang.support.java.lomboksupport.LombokConfig;
import io.github.potjerodekool.nabu.tools.CompilerContext;
import io.github.potjerodekool.nabu.tree.element.ClassDeclaration;

import java.util.regex.Pattern;

/**
 * {@code @CustomLog}: the logger of {@code lombok.log.custom.declaration} in {@code lombok.config}, written as
 * {@code LoggerType FactoryType.method(TYPE)} ({@code TYPE} is {@code C.class}, {@code NAME} is
 * {@code C.class.getName()}, no parameter is also possible).
 */
public class CustomLogHandler extends AbstractAnnotationHandler {

    private static final Pattern DECLARATION =
            Pattern.compile("\\s*([\\w.$]+)\\s+([\\w.$]+)\\.(\\w+)\\(\\s*(\\w*)\\s*\\)\\s*");

    private final CompilerContext context;

    public CustomLogHandler(final CompilerContext context) {
        this.context = context;
    }

    @Override
    public String getAnnotationName() {
        return "lombok.CustomLog";
    }

    @Override
    public void handle(final ClassDeclaration classDeclaration, final ClassSymbol classSymbol) {
        final var declaration = LombokConfig.of(context, classSymbol).get("lombok.log.custom.declaration");
        if (declaration == null) {
            return;
        }
        final var matcher = DECLARATION.matcher(declaration);
        if (!matcher.matches() || !("TYPE".equals(matcher.group(4)) || "NAME".equals(matcher.group(4)) || matcher.group(4).isEmpty())) {
            return;
        }
        new LoggerHandler(context, getAnnotationName(), matcher.group(1), matcher.group(2), matcher.group(3),
                "NAME".equals(matcher.group(4)), matcher.group(4).isEmpty())
                .handle(classDeclaration, classSymbol);
    }
}
