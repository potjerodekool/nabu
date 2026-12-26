package io.github.potjerodekool.nabu.tree;

import io.github.potjerodekool.nabu.tree.expression.ExpressionTree;
import io.github.potjerodekool.nabu.tree.impl.CConstantCaseLabel;

/**
 * A constant case label.
 * <pre>{@code
 * switch (value) {
 *     case 10 -> {
 *
 *     }
 * }
 * }</pre>
 */
public sealed interface ConstantCaseLabel extends CaseLabel permits CConstantCaseLabel {
    ExpressionTree getExpression();

    static ConstantCaseLabel create(final ExpressionTree expression,
                                    final int lineNumber,
                                    final int columnNumber) {
        return new CConstantCaseLabel(expression, lineNumber, columnNumber);
    }
}
