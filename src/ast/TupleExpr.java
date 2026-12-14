package ast;

import compile.CompileEnv;
import compile.ast.Statement;
import java.util.ArrayList;
import java.util.List;
import typecheck.ExpOutcome;
import typecheck.NTCEnv;
import typecheck.ScopeContext;
import typecheck.TypeSym;
import typecheck.VisitEnv;
import typecheck.exceptions.SemanticException;

/**
 * Several values returned together: the {@code (a, b, c)} in {@code return (a, b, c);}.
 *
 * A tuple is not a value in SCIF: it may only appear directly after `return`, and
 * Return checks and compiles each element itself. Anywhere else it is an error.
 */
public class TupleExpr extends Expression {
    private final List<Expression> elements;

    public TupleExpr(List<Expression> elements) {
        this.elements = elements;
    }

    public List<Expression> elements() {
        return elements;
    }

    private SemanticException notAValue() {
        return new SemanticException("several values in parentheses can only be returned "
                + "(return (a, b, ...);)", location);
    }

    @Override
    public ScopeContext genTypeConstraints(NTCEnv env, ScopeContext parent) throws SemanticException {
        throw notAValue();
    }

    @Override
    protected ExpOutcome genFlowConstraints(VisitEnv env, boolean tail_position) throws SemanticException {
        throw notAValue();
    }

    @Override
    protected TypeSym staticType(VisitEnv env) throws SemanticException {
        throw notAValue();
    }

    @Override
    public compile.ast.Expression solidityCodeGen(List<Statement> result, CompileEnv code) {
        throw new UnsupportedOperationException("a tuple is compiled by the return statement");
    }

    @Override
    public boolean typeMatch(Expression expression) {
        if (!(expression instanceof TupleExpr t) || t.elements.size() != elements.size()) {
            return false;
        }
        for (int i = 0; i < elements.size(); ++i) {
            if (!elements.get(i).typeMatch(t.elements.get(i))) {
                return false;
            }
        }
        return true;
    }

    @Override
    public List<Node> children() {
        return new ArrayList<>(elements);
    }
}
