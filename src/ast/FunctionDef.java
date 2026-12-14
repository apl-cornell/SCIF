package ast;

import compile.CompileEnv;
import compile.CompileEnv.ScopeType;
import compile.ast.Argument;
import compile.ast.Call;
import compile.ast.Constructor;
import compile.ast.Function;
import compile.ast.Return;
import compile.ast.SingleVar;
import compile.ast.Type;
import compile.ast.VarDec;
import java.util.ArrayList;
import java.util.List;
import java.util.Map.Entry;
import java.util.stream.Collectors;

import typecheck.exceptions.SemanticException;
import typecheck.sherrlocUtils.Constraint;
import typecheck.sherrlocUtils.Inequality;
import typecheck.sherrlocUtils.Relation;
import typecheck.*;

import java.util.HashMap;
import java.util.Map;

public class FunctionDef extends FunctionSig {

    private static boolean DEBUG = false;

    Block body;

    public FunctionDef(String name, FuncLabels funcLabels, Arguments args,
            List<Statement> body, List<String> decoratorList, LabeledType rtn, boolean isConstructor,
            CodeLocation location) {
        super(name, funcLabels, args, decoratorList, rtn, isConstructor, location);
        this.body = new Block(body);
    }
    public FunctionDef(String name, FuncLabels funcLabels, Arguments args,
            List<Statement> body, List<String> decoratorList, LabeledType rtn, boolean isConstructor, boolean isBuiltIn,
            CodeLocation location) {
        super(name, funcLabels, args, decoratorList, rtn, isConstructor, isBuiltIn, location);
        this.body = new Block(body);
    }

    public FunctionDef(FunctionSig funcSig, List<Statement> body) {
        super(funcSig);
        this.body = new Block(body);
    }


    @Override
    public ScopeContext genTypeConstraints(NTCEnv env, ScopeContext parent) throws SemanticException {
//        if (isSuperConstructor()) return null;
        //env.setCurSymTab(new SymTab(env.curSymTab()));
        env.enterNewScope();
        // add args to local sym;
        String funcName = this.name;
        if (DEBUG) System.err.println("entering method: " + name + " " + body.statements().size());
        FuncSym funcSym = ((FuncSym) env.getCurSym(funcName));
        Map<ExceptionTypeSym, Boolean> exceptionTypeSyms = new HashMap<>();
        for (Map.Entry<ExceptionTypeSym, Label> t : funcSym.exceptions.entrySet()) {
            exceptionTypeSyms.put(t.getKey(), true);
        }

        ScopeContext now = new ScopeContext(this, parent, exceptionTypeSyms);
        scopeContext = now;
        passScopeContext();

        // add built-in vars
        addBuiltInVars(env.curSymTab(), now);

        if (hasResultVar()) addBuiltInResult(env.curSymTab(), now);

        for (Arg arg : this.args.args()) {
            arg.genTypeConstraints(env, now);
        }
        funcLabels.genTypeConstraints(env, now);
        if (funcSym.returnType != null) {
            env.addCons(new Constraint(new Inequality(funcSym.returnTypeSLC(), Relation.EQ,
                    funcSym.returnType.toSHErrLocFmt()), env.globalHypothesis(), location,
                    "The return type of the method is its declared return type"));
        }

//        env.enterMethod(getName());
        if (isConstructor()) {
            env.enterConstructor();
//            System.err.println("containing statments: " + name + " " + body.size() + " from " + env.curContractSym().getName());
        }
        //if (!isBuiltIn()) {
            // TODO: add support for signatures
            body.genTypeConstraints(env, now);
        if (isConstructor()) {
            // TODO(steph): fix assert
            if (!env.superCalled()) throw new SemanticException("constructor of super contract is not called in the constructor of " + env.currentSourceFileFullName(), location);
            env.leaveConstructor();
        }
        //}
        //env.setCurSymTab(env.curSymTab().getParent());
//        env.exitMethod();
        env.exitNewScope();
        return now;
    }


    @Override
    public PathOutcome IFCVisit(VisitEnv env, boolean tail_info) throws SemanticException {
        if (isBuiltIn() || isNative() || isSuperConstructor()) return null;
        env.incScopeLayer();
        env.enterNewMethod(getName());
        addBuiltInVars(env.curSymTab, scopeContext);
        if (hasResultVar()) {
            addBuiltInResult(env.curSymTab, scopeContext);
        }
        List<String> builtInNames = new ArrayList<>(List.of(Utils.LABEL_SENDER, Utils.LABEL_PAYVALUE));
        builtInNames.addAll(Utils.BUILTIN_INMETHOD_VARS.keySet());
        for (String builtInName : builtInNames) {
            VarSym builtIn = env.getVar(builtInName);
            env.checkEqual(builtIn.labelNameSLC(), builtIn.labelValueSLC(), location,
                    "The label of built-in variable " + builtInName + " may be wrong");
        }

        for (Entry<String, VarSym> entry: env.curSymTab.getVars().entrySet()) {
            VarSym varSym = entry.getValue();
            if (varSym.isPrincipalTyped()) {
                env.addPrincipal(varSym);
            }
        }

        String funcLocalName = name;

        String ifNamePc = Utils.getLabelNamePc(scopeContext.getSHErrLocName());
        FuncSym funcSym = env.getFunc(funcLocalName);
        env.setCurFuncSym(funcSym);
        String funcFullName = funcSym.toSHErrLocFmt();
        // Context curContext = new Context(ifNamePc, Utils.getLabelNameFuncRtnLock(funcName), Utils.getLabelNameInLock(location));
        String inLockName = Utils.getLabelNameInLock(funcFullName);
        String outLockName = Utils.getLabelNameFuncRtnLock(funcFullName);
        String outPcName = Utils.getLabelNameFuncRtnPc(funcFullName);
        Context curContext = new Context(ifNamePc, inLockName);

        String ifNameCall = funcSym.internalPcSLC();
        env.checkTrustEqual(ifNameCall, ifNamePc, funcLabels.to_pc.location,
                "Control flow in the method body starts at its internal begin label");

//        String ifNameContract = env.curContractSym().getLabelNameContract();
//        env.addTrustConstraint(new Constraint(new Inequality(ifNameContract, ifNameCall), env.hypothesis(),
//                funcLabels.begin_pc.location,
//                "This contract should be trusted enough to call this method"));

        String ifNameGamma = funcSym.getLabelNameCallGamma();
        env.checkTrustedBy(inLockName, ifNamePc, funcLabels.to_pc.location,
                "The reentrancy lock held on entry must be trusted at least as much as the internal begin label");
        env.checkFlow(Utils.joinLabels(inLockName, outLockName), ifNameGamma,
                funcLabels.gamma_label.location,
                "The method body must maintain the reentrancy lock label in its signature");

        Context funcBeginContext = curContext;
        PsiUnit funcEndContext = new PsiUnit(outPcName, outLockName);
        // env.inContext = funcBeginContext;
        // env.outContext = funcEndContext;

        args.genConsVisit(env, false);
        // Context prev = new Context(env.prevContext);//, prev2 = null;
        env.inContext = funcBeginContext;
        PathOutcome CO = body.IFCVisit(env, tail_info);
        PathOutcome escaping = CO.withoutNormalPath(); // exception paths leaving the body
        escaping.psi.remove(Utils.getReturnPathException());
        if (!body.isEmpty() && CO.existsNormalPath()) {
            if (DEBUG) System.err.println("method: " + funcLocalName);
            List<Statement> stmts = body.statements();
            Utils.contextFlow(env, CO.getNormalPath().c(), funcEndContext.c(),
                    stmts.get(stmts.size() - 1).location);
        }

        // Each exception that escapes must be trusted at its declared label, and must
        // maintain the declared locks.
        for (Map.Entry<ExceptionTypeSym, PsiUnit> exp : escaping.psi.entrySet()) {
            Label declared = funcSym.exceptions.get(exp.getKey());
            if (declared == null) {
                throw new AssertionError("undeclared exception escapes " + funcLocalName
                        + ": " + exp.getKey().getName());
            }
            Context c = exp.getValue().c;
            env.checkFlow(c.pc, declared.toSHErrLocFmt(), declared.location(),
                    "Control flow that throws " + exp.getKey().getName()
                            + " must be trusted at its declared label");
            env.checkFlow(Utils.joinLabels(inLockName, c.lambda), ifNameGamma,
                    funcLabels.gamma_label.location,
                    "The method body must maintain the reentrancy lock label in its signature"
                            + " when it throws " + exp.getKey().getName());
        }

        env.decScopeLayer();
        env.exitMethod();

        return null;
    }

    private boolean isSuperConstructor() {
        return Utils.isSuperConstructor(name);
    }
    /*public void findPrincipal(HashSet<String> principalSet) {
        if (sig.name instanceof LabeledType) {
            ((LabeledType) sig.name).ifl.findPrincipal(principalSet);
        }
        sig.args.findPrincipal(principalSet);

        if (sig.rnt instanceof LabeledType) {
            ((LabeledType) sig.rnt).ifl.findPrincipal(principalSet);
        }
    }*/

    @Override
    public Function solidityCodeGen(CompileEnv code) {
        code.setCurrentMethod(this, returnSolType(code));
        code.enterNewVarScope();
        code.pushScope(ScopeType.METHOD);
        code.clearExceptionManager();
        boolean pub = false;
        boolean payable = false;
        if (decoratorList != null) {
            if (decoratorList.contains(Utils.PUBLIC_DECORATOR)) {
                pub = true;
            }
            if (decoratorList.contains(Utils.PAYABLE_DECORATOR)) {
                payable = true;
            }
        }

        if (isConstructor()) {
            List<Argument> arguments = args.solidityCodeGen(code);
            List<compile.ast.Statement> statements = new ArrayList<>();
            compile.Utils.addBuiltInVars(true, statements, code);
            statements.addAll(body.solidityCodeGen(code));
            code.exitVarScope();
            code.popScope();
            return new Constructor(arguments, statements);
        } else {
            // create two functions:
            //  a private function which implements the real deal and
            //  a public function whose name is hashed and call the private function
            String methodName = isPublic ? Utils.methodNameHash(name, this) : name;
            List<compile.ast.Statement> statements = new ArrayList<>();
            List<compile.ast.Statement> wapperStatements = new ArrayList<>();
            compile.Utils.addBuiltInVars(isPublic, statements, code);
            if (isPublic) {
                compile.Utils.addBuiltInVars(isPublic, wapperStatements, code);
            }
            List<Argument> arguments = args.solidityCodeGen(code);
            Type returnType, originalReturnType = returnSolType(code);
            if (exceptionFree()) {
                returnType = originalReturnType;
            } else {
                if (!returnVoid()) {
                    statements.add(new VarDec(originalReturnType, compile.Utils.RESULT_VAR_NAME));
                }
                returnType = compile.Utils.UNIVERSAL_RETURN_TYPE;
                for (LabeledType iftype: exceptionList) {
                    code.getExceptionId(code.findExceptionTypeSym(iftype.type().name));
                }
            }
                    // = Function.builtInVarDefs(exceptionHandlingFree(), originalReturnType);
            /*
                f{pc}(x_i{l_i}) from sender
                assert sender => pc, l_i
             */
            if (pub && !isNative()) {
                wapperStatements.addAll(code.enterFuncCheck(funcLabels, args));
//                statements.addAll(code.enterFuncCheck(funcLabels, args));
            }
            statements.addAll(body.solidityCodeGen(code));

            if (!exceptionFree()) {
                statements.addAll(code.compileReturn(rtn.type().isVoid() ? null : new SingleVar(
                        compile.Utils.RESULT_VAR_NAME)));
            }
            code.exitVarScope();
            code.popScope();
            if (isPublic) {
                code.addTemporaryFunction(new Function(name, arguments, returnType, false, false, statements));
                wapperStatements.add(new Return(new Call(name, arguments.stream().map(arg -> new SingleVar(arg.name())).collect(
                        Collectors.toList()))));

                if (isClosurable() && !isNative()) {
                    code.enterNewVarScope();
                    code.pushScope(ScopeType.METHOD);

                    List<compile.ast.Statement> closureStatements = new ArrayList<>();
                    compile.Utils.addBuiltInVars(true, closureStatements, code);
                    closureStatements.addAll(code.enterClosureFuncCheck(funcLabels, args));
                    closureStatements.add(new Return(new Call(name,
                            arguments.stream().map(arg -> new SingleVar(arg.name()))
                                    .collect(Collectors.toList()))));
                    
                    List<Argument> closureArguments = new ArrayList<>(arguments);
                    closureArguments.add(new Argument(
                            new compile.ast.ArrayType(new compile.ast.PrimitiveType(compile.Utils.PRIMITIVE_TYPE_ADDRESS_NAME)),
                            "lExtBef"));
                    
                    code.markLabelRuntimeRequired();
                    code.addTemporaryFunction(new Function(
                            typecheck.Utils.closureMethodNameHash(name, signature()),
                            closureArguments, returnType, pub, payable, closureStatements));
                    
                    code.exitVarScope();
                    code.popScope();
                }
                return new Function(methodName, arguments, returnType, pub, payable, wapperStatements);
            } else {
                return new Function(methodName, arguments, returnType, pub, payable, statements);
            }
        }
    }

    private boolean exceptionHandlingFree() {
        return exceptionFree() && body.exceptionHandlingFree();
    }

    @Override
    public List<Node> children() {
        List<Node> rtn = super.children();
        rtn.add(body);
        return rtn;
    }

    public void renameSuperCall(String extendsContractName) {
        List<Statement> newBody = new ArrayList<>();
        for (Statement s: body.statements()) {
            if (s instanceof ast.CallStatement callStatement) {
                CallStatement newS = new CallStatement(callStatement);
                newS.call.checkAndRenameSuper(extendsContractName);
                newBody.add(new CallStatement(new ast.Call()));
            } else {
                newBody.add(s);
            }
        }
    }

    public Type returnSolType(CompileEnv code) {
        return rtn.type().solidityCodeGen(code);
    }
//    @Override
//    public String toSHErrLocFmt() {
//        return this.getClass().getSimpleName() + "." + name() + "." + location;
//    }
}
