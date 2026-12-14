package ast;

import compile.CompileEnv;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import typecheck.NTCEnv;
import typecheck.ScopeContext;
import typecheck.exceptions.SemanticException;

/**
 * The return type of a method that returns several values:
 * {@code function f() returns (uint{this}, address{sender})}.
 *
 * Each component carries its own type and label. A tuple type only appears as a
 * method's return type: it is created by the parser from a `returns (...)` list with
 * two or more entries.
 */
public class TupleType extends Type {
    private final List<LabeledType> components;

    public TupleType(List<LabeledType> components) {
        super(tupleName(components));
        this.components = components;
    }

    /** "(uint,address)": the component type names, without labels. */
    private static String tupleName(List<LabeledType> components) {
        return "(" + components.stream().map(c -> c.type().name())
                .collect(Collectors.joining(",")) + ")";
    }

    public List<LabeledType> components() {
        return components;
    }

    public int arity() {
        return components.size();
    }

    /** Components without an explicit label get the method's default return label. */
    @Override
    public void setToDefault(IfLabel ifl) {
        for (LabeledType c : components) {
            c.setToDefault(ifl);
        }
    }

    @Override
    public ScopeContext genTypeConstraints(NTCEnv env, ScopeContext parent) throws SemanticException {
        ScopeContext now = new ScopeContext(this, parent);
        for (LabeledType c : components) {
            c.genTypeConstraints(env, now);
        }
        return now;
    }

    /** Same arity, and each component has the same type and label. */
    @Override
    public boolean typeMatch(Type other) {
        if (!(other instanceof TupleType t) || t.arity() != arity()) {
            return false;
        }
        for (int i = 0; i < arity(); ++i) {
            if (!components.get(i).typeMatch(t.components.get(i))) {
                return false;
            }
        }
        return true;
    }

    @Override
    public boolean isPrimitive() {
        return false;
    }

    @Override
    public String toSolCode() {
        return "(" + components.stream().map(c -> c.type().toSolCode())
                .collect(Collectors.joining(", ")) + ")";
    }

    @Override
    public compile.ast.Type solidityCodeGen(CompileEnv code) {
        List<compile.ast.Type> types = new ArrayList<>();
        for (LabeledType c : components) {
            types.add(c.type().solidityCodeGen(code));
        }
        return new compile.ast.TupleType(types);
    }

    @Override
    public List<Node> children() {
        return new ArrayList<>(components);
    }
}
