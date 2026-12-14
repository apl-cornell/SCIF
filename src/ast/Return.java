package ast;

import compile.CompileEnv;
import compile.ast.Type;
import java.util.HashMap;
import java.util.List;

import typecheck.exceptions.SemanticException;
import typecheck.sherrlocUtils.Relation;
import typecheck.*;

import java.util.ArrayList;

public class Return extends Statement {

    Expression value;

    public Return(Expression value) {
        this.value = value;
    }

    public Return() {
        this.value = null;
    }

    public ScopeContext genTypeConstraints(NTCEnv env, ScopeContext parent) throws SemanticException {
        ScopeContext now = new ScopeContext(this, parent);
        FuncSym funcSym = Utils.getCurrentFuncInfo(env, now);
        if (value == null && !funcSym.returnType.isVoid()) {
            throw new SemanticException("missing return value: the method returns "
                    + funcSym.returnType.getName(), location);
        }
        if (value != null && funcSym.returnType.isVoid()) {
            throw new SemanticException("a method that returns void cannot return a value",
                    value.location);
        }
        if (value instanceof TupleExpr tuple) {
            // return (a, b, ...): one value per declared return type, each of that type.
            if (!(funcSym.returnType instanceof TupleTypeSym t)) {
                throw new SemanticException("this method returns a single value, "
                        + "but several are returned here", location);
            }
            if (tuple.elements().size() != t.arity()) {
                throw new SemanticException("this method returns " + t.arity()
                        + " values, but " + tuple.elements().size() + " are returned here", location);
            }
            for (int i = 0; i < t.arity(); ++i) {
                Expression element = tuple.elements().get(i);
                ScopeContext elementType = element.genTypeConstraints(env, now);
                env.addCons(elementType.genTypeConstraints(t.elementTypes.get(i).toSHErrLocFmt(),
                        Relation.EQ, env, element.location,
                        "Each returned value must have its declared return type"));
            }
        } else if (funcSym.returnType instanceof TupleTypeSym t) {
            throw new SemanticException("this method returns " + t.arity()
                    + " values: return them as return (a, b, ...);", location);
        } else if (value != null) {
            ScopeContext rtn = value.genTypeConstraints(env, now);
            env.addCons(now.genTypeConstraints(rtn, Relation.EQ, env, location, "A return statement has the type of its value"));
        }

        env.addCons(
                now.genTypeConstraints(funcSym.returnTypeSLC(), Relation.EQ, env, location, "The returned value must have the return type of the method"));
        return now;
    }

    @Override
    public PathOutcome IFCVisit(VisitEnv env, boolean tail_position) throws SemanticException {
        Context beginContext = env.inContext;
        Context endContext = new Context(typecheck.Utils.getLabelNamePc(toSHErrLocFmt()),
                typecheck.Utils.getLabelNameLock(toSHErrLocFmt()));
        // String prevLock = env.prevContext.lambda;
        String ifNamePc = Utils.getLabelNamePc(scopeContext.getSHErrLocName());

        //env.context = curContext;
        // int occur = env.ctxt.indexOf(".");
        String funcName = scopeContext.getFuncName();
        FuncSym funcSym = env.getFunc(funcName);
        // String ifNameRtnLock = funcSym.getLabelNameRtnLock();
        String ifNameRtnValue = funcSym.returnSLC();
        String ifRtnLockName = funcSym.getLabelNameCallGamma();
        PathOutcome psi = new PathOutcome();
        if (value == null) {
            env.checkFlow(ifNamePc, ifNameRtnValue, location,
                    "Control flow must be trusted at the label of the return value to return");
            psi.setReturnPath(env.inContext);
            return psi;
        }

        if (value instanceof TupleExpr tuple) {
            return tupleIFCVisit(env, tuple, funcSym, beginContext, endContext, ifNamePc, ifRtnLockName);
        }

        ExpOutcome vo = value.genIFConstraints(env, true);
        Context expContext = vo.psi.getNormalPath().c;
        String ifNameValue = vo.valueLabelName;
        env.checkFlow(ifNameValue, ifNameRtnValue, location,
                "The returned value must be trusted at the label of the return value");
        env.checkFlow(ifNamePc, ifNameRtnValue, location,
                "Control flow must be trusted at the label of the return value to return");

        if (funcSym.returnType instanceof typecheck.ClosureTypeSym targetCs) {
            ClosureCreation.checkFlowInto(value, targetCs, new java.util.HashMap<>(), env, location,
                "The returned closure's labels must be compatible with the declared return type");
        }

        env.checkFlow(Utils.joinLabels(endContext.lambda, beginContext.lambda), ifRtnLockName,
                location, "The method must maintain its reentrancy lock label when it returns");
        PsiUnit pathn = vo.psi.getNormalPath();
        vo.psi.removeNormalPath();
        vo.psi.setReturnPath(pathn.c);

        return vo.psi;
    }

    /**
     * return (a, b, ...): the elements are evaluated left to right (like the operands of
     * a binary operator), and each element, and the control flow, must flow to that
     * element's own declared label.
     */
    private PathOutcome tupleIFCVisit(VisitEnv env, TupleExpr tuple, FuncSym funcSym,
            Context beginContext, Context endContext, String ifNamePc, String ifRtnLockName)
            throws SemanticException {
        TupleTypeSym t = (TupleTypeSym) funcSym.returnType;
        List<Expression> elements = tuple.elements();
        List<ExpOutcome> outcomes = new ArrayList<>();
        for (int i = 0; i < elements.size(); ++i) {
            Expression element = elements.get(i);
            boolean last = i == elements.size() - 1;
            if (i > 0) {
                Expression previous = elements.get(i - 1);
                env.inContext = Utils.genNewContextAndConstraints(env, false,
                        outcomes.get(i - 1).psi.getNormalPath().c, beginContext.lambda,
                        previous.nextPcSHL(), previous.location);
            }
            ExpOutcome vo = element.genIFConstraints(env, last);
            String ifNameElementLabel = t.elementLabels.get(i).toSHErrLocFmt();
            env.checkFlow(vo.valueLabelName, ifNameElementLabel, element.location,
                    "Value must be trusted to be returned");
            env.checkFlow(ifNamePc, ifNameElementLabel, element.location,
                    "Control flow must be trusted to return");
            if (!last) {
                env.checkFlow(vo.psi.getNormalPath().c.lambda, beginContext.lambda, element.location,
                        Utils.ERROR_MESSAGE_LOCK_IN_NONLAST_OPERATION);
            }
            outcomes.add(vo);
        }

        env.checkFlow(Utils.joinLabels(endContext.lambda, beginContext.lambda), ifRtnLockName,
                location, "Reentrancy locks must be respected to return");
        // Control returns after the last element; earlier elements' other paths are kept.
        PathOutcome psi = outcomes.get(outcomes.size() - 1).psi;
        PsiUnit pathn = psi.getNormalPath();
        for (int i = 0; i < outcomes.size() - 1; ++i) {
            psi.join(outcomes.get(i).psi);
        }
        psi.removeNormalPath();
        psi.setReturnPath(pathn.c);
        return psi;
    }

    @Override
    public List<compile.ast.Statement> solidityCodeGen(CompileEnv code) {
        List<compile.ast.Statement> result = new ArrayList<>();
        if (value instanceof TupleExpr tuple) {
            // Methods returning several values cannot throw (checked in FunctionSig), so
            // inside the method body this is a plain Solidity `return (a, b, ...);`.
            if (code.currentScope() != CompileEnv.ScopeType.METHOD) {
                throw new UnsupportedOperationException(
                        "returning several values inside try or atomic is not supported yet");
            }
            List<compile.ast.Expression> values = new ArrayList<>();
            for (Expression element : tuple.elements()) {
                values.add(element.solidityCodeGen(result, code));
            }
            result.add(new compile.ast.Return(values));
            return result;
        }
        // if inside any try/atomic,
        // otherwise,
        result.addAll(code.compileReturn(value != null ? value.solidityCodeGen(result, code) : null));
        assert result.size() > 0;
        return result;
    }

    @Override
    public ArrayList<Node> children() {
        ArrayList<Node> rtn = new ArrayList<>();
        if (value != null) {
            rtn.add(value);
        }
        return rtn;
    }

    @Override
    protected java.util.Map<String,? extends Type> readMap(CompileEnv code) {
        return value != null ? value.readMap(code) : new HashMap<>();
    }
}
