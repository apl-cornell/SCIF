package ast;

import compile.CompileEnv;
import compile.ast.Attr;
import compile.ast.ExternalCall;
import compile.ast.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import typecheck.ArrayTypeSym;
import typecheck.BuiltInT;
import typecheck.BuiltinTypeSym;
import typecheck.Context;
import typecheck.ExpOutcome;
import typecheck.NTCEnv;
import typecheck.PathOutcome;
import typecheck.PsiUnit;
import typecheck.ScopeContext;
import typecheck.TypeSym;
import typecheck.Utils;
import typecheck.VarSym;
import typecheck.VisitEnv;
import typecheck.exceptions.SemanticException;
import typecheck.sherrlocUtils.Relation;

/**
 * A built-in operation on an array, written {@code a.op(args)}: {@code push(x)}, {@code pop()}
 * or {@code length()}, or {@code length()} on a bytes value. The parser cannot tell it from a
 * call, so the regular type check resolves a {@link Call} to it.
 */
public class ArrayOperation extends Expression {

    private final Expression array;
    private final String op;
    private final List<Expression> args;

    /** The operation {@code op} on the array {@code array}, with arguments {@code args}. */
    ArrayOperation(Expression array, String op, List<Expression> args) {
        this.array = array;
        this.op = op;
        this.args = args;
    }

    /** Whether t is the built-in bytes type, whose only operation is length(). */
    static boolean isBytesType(TypeSym t) {
        return t instanceof BuiltinTypeSym
                && t.getName().equals(Utils.BuiltinType2ID(BuiltInT.BYTES));
    }

    @Override
    public ScopeContext genTypeConstraints(NTCEnv env, ScopeContext parent)
            throws SemanticException {
        ScopeContext now = new ScopeContext(this, parent);
        if (!(array instanceof Name)) {
            array.genTypeConstraints(env, now);
        }
        TypeSym receiverType = array.getVarInfo(env).typeSym;
        if (isBytesType(receiverType)) {
            // b.length() on a bytes value: returns uint, like an array's length().
            // (string has no length in Solidity, so it is deliberately not accepted.)
            if (!op.equals("length")) {
                throw new SemanticException("type error: unknown bytes operator " + op
                        + " (only length() is supported)", location);
            }
            if (!args.isEmpty()) {
                throw new SemanticException("length expects 0 arguments", location);
            }
            TypeSym uintType = (TypeSym) env.getSym(BuiltInT.UINT);
            env.addCons(now.genTypeConstraints(uintType.toSHErrLocFmt(), Relation.EQ, env,
                    location, "length() returns a uint"));
            return now;
        }
        ArrayTypeSym arrayType = (ArrayTypeSym) receiverType;
        String elementType = arrayType.valueType.toSHErrLocFmt();
        TypeSym voidType = (TypeSym) env.getSym(BuiltInT.VOID);
        switch (op) {
            case "pop" -> {
                if (!args.isEmpty()) {
                    throw new SemanticException("pop expects 0 arguments", location);
                }
                env.addCons(now.genTypeConstraints(voidType.toSHErrLocFmt(), Relation.EQ, env,
                        location, "pop() returns no value"));
            }
            case "push" -> {
                if (args.size() != 1) {
                    throw new SemanticException("push expects 1 argument", location);
                }
                Expression arg = args.get(0);
                ScopeContext argContext = arg.genTypeConstraints(env, now);
                env.addCons(argContext.genTypeConstraints(elementType, Relation.GEQ, env,
                        arg.location, "The pushed element must have the array's element type"));
                env.addCons(now.genTypeConstraints(voidType.toSHErrLocFmt(), Relation.EQ, env,
                        location, "push() returns no value"));
            }
            case "length" -> {
                if (!args.isEmpty()) {
                    throw new SemanticException("length expects 0 arguments", location);
                }
                TypeSym uintType = (TypeSym) env.getSym(BuiltInT.UINT);
                env.addCons(now.genTypeConstraints(uintType.toSHErrLocFmt(), Relation.EQ, env,
                        location, "length() returns a uint"));
            }
            default -> throw new SemanticException("type error: unknown array operator",
                    location);
        }
        return now;
    }

    /**
     * {@code push} and {@code pop} modify the array, so the control flow, and the element
     * pushed, must be trusted at the array's location. {@code length} is trusted as much as
     * the array.
     */
    @Override
    protected ExpOutcome genFlowConstraints(VisitEnv env, boolean tail_position)
            throws SemanticException {
        Context beginContext = env.inContext;
        Context endContext = new Context(Utils.getLabelNamePc(toSHErrLocFmt()),
                Utils.getLabelNameLock(toSHErrLocFmt()));
        PathOutcome psi = new PathOutcome(new PsiUnit(endContext));
        List<String> argLabels = new ArrayList<>();
        for (Expression arg : args) {
            ExpOutcome ao = arg.genIFConstraints(env, false);
            psi.joinExe(ao.psi);
            argLabels.add(ao.valueLabelName);
            env.inContext = Utils.genNewContextAndConstraints(env, false,
                    ao.psi.getNormalPath().c, beginContext.lambda, arg.nextPcSHL(),
                    arg.location);
        }
        ExpOutcome vo = array.genIFConstraints(env, false);
        psi.joinExe(vo.psi);
        String ifNamePc = Utils.getLabelNamePc(scopeContext.getSHErrLocName());
        String result = ifNamePc;
        if (op.equals("length")) {
            result = vo.valueLabelName;
        } else {
            String arrayLocation = array.genLocationConstraints(env).valueLabelName;
            env.checkFlow(ifNamePc, arrayLocation, location,
                    "Control flow must be trusted at the label of the array to modify it");
            if (op.equals("push")) {
                env.checkFlow(argLabels.get(0), arrayLocation, location,
                        "The pushed element must be trusted at the label of the array");
            }
        }
        Utils.contextFlow(env, psi.getNormalPath().c, endContext, location);
        if (!tail_position) {
            env.checkFlow(psi.getNormalPath().c.lambda, beginContext.lambda, location,
                    Utils.ERROR_MESSAGE_LOCK_IN_NONLAST_OPERATION);
        }
        return new ExpOutcome(result, psi);
    }

    @Override
    protected TypeSym staticType(VisitEnv env) {
        return env.builtinType(op.equals("length") ? BuiltInT.UINT : BuiltInT.VOID);
    }

    @Override
    public compile.ast.Expression solidityCodeGen(List<Statement> result, CompileEnv code) {
        List<compile.ast.Expression> argExps = new ArrayList<>();
        for (Expression arg : args) {
            argExps.add(arg.solidityCodeGen(result, code));
        }
        compile.ast.Expression target = array.solidityCodeGen(result, code);
        if (op.equals("length")) {
            return new Attr(target, op);
        }
        return new ExternalCall(target, op, argExps, null);
    }

    @Override
    public boolean typeMatch(Expression expression) {
        if (!(expression instanceof ArrayOperation o) || !op.equals(o.op)
                || !array.typeMatch(o.array) || args.size() != o.args.size()) {
            return false;
        }
        for (int i = 0; i < args.size(); ++i) {
            if (!args.get(i).typeMatch(o.args.get(i))) {
                return false;
            }
        }
        return true;
    }

    @Override
    public Map<String, compile.ast.Type> readMap(CompileEnv code) {
        Map<String, compile.ast.Type> result = new HashMap<>();
        for (Expression arg : args) {
            result.putAll(arg.readMap(code));
        }
        return result;
    }

    @Override
    public List<Node> children() {
        List<Node> rtn = new ArrayList<>();
        rtn.add(array);
        rtn.addAll(args);
        return rtn;
    }
}
