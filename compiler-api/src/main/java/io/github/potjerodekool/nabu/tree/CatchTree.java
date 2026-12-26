package io.github.potjerodekool.nabu.tree;

import io.github.potjerodekool.nabu.tree.impl.CCatchTree;
import io.github.potjerodekool.nabu.tree.statement.BlockStatementTree;
import io.github.potjerodekool.nabu.tree.statement.VariableDeclaratorTree;

/**
 * A catch tree.
 * <pre>{@code
 * catch (Exception e)
 * }</pre>
 */
public sealed interface CatchTree extends Tree permits CCatchTree {

    VariableDeclaratorTree getVariable();
    BlockStatementTree getBody();
}
