package typecheck;

import compile.ast.TupleType;
import compile.ast.Type;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * The type symbol for a method that returns several values (see ast.TupleType).
 *
 * elementLabels holds each component's integrity label. It is filled for the IFC
 * check and may hold nulls for regular type checking, which ignores labels.
 */
public class TupleTypeSym extends TypeSym {
    public final List<TypeSym> elementTypes;
    public final List<Label> elementLabels;

    public TupleTypeSym(List<TypeSym> elementTypes, List<Label> elementLabels, ScopeContext defContext) {
        super(getTupleName(elementTypes), defContext);
        this.elementTypes = elementTypes;
        this.elementLabels = elementLabels;
    }

    /** "Tuple.uint.address": two tuple types share a name iff their component types match. */
    public static String getTupleName(List<TypeSym> elementTypes) {
        return "Tuple." + elementTypes.stream().map(TypeSym::getName).collect(Collectors.joining("."));
    }

    public int arity() {
        return elementTypes.size();
    }

    @Override
    public Type getType() {
        List<Type> types = new ArrayList<>();
        for (TypeSym t : elementTypes) {
            types.add(t.getType());
        }
        return new TupleType(types);
    }
}
