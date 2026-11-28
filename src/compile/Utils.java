package compile;

import ast.*;
import compile.ast.Argument;
import compile.ast.Attr;
import compile.ast.Call;
import compile.ast.Expression;
import compile.ast.Literal;
import compile.ast.PrimitiveType;
import compile.ast.SingleVar;
import compile.ast.SolNode;
import compile.ast.Statement;
import compile.ast.TupleType;
import compile.ast.Type;
import compile.ast.VarDec;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

public class Utils {
    public static final String DEFAULT_SOLITIDY_VERSION = "0.8.27";
    public static final String PUBLIC_DECORATOR = "public";
    public static final String PAYABLE_DECORATOR = "payable";
    public static final String PRIVATE_DECORATOR = "private";
    public static final String CONSTRUCTOR_NAME = "constructor";
    public static final String RESULT_PATH_NAME = "resultPath";
    public static final String EXCEPTION_RECORDER_NAME = "lastThrownException";
    public static final String EXCEPTION_RECORDER_DATA_NAME = "lastThrownExceptionData";

    public static final PrimitiveType PRIMITIVE_TYPE_UINT = new PrimitiveType(Utils.PRIMITIVE_TYPE_UINT_NAME);
    public static final PrimitiveType PRIMITIVE_TYPE_BYTES = new PrimitiveType(Utils.PRIMITIVE_TYPE_BYTES_NAME);
    public static final PrimitiveType PRIMITIVE_TYPE_BOOL = new PrimitiveType(Utils.PRIMITIVE_TYPE_BOOL_NAME);
    public static final String PRIMITIVE_TYPE_UINT_NAME = "uint";
    public static final String PRIMITIVE_TYPE_BYTES_NAME = "bytes";
    public static final String PRIMITIVE_TYPE_BOOL_NAME = "bool";
    public static final TupleType UNIVERSAL_RETURN_TYPE = new TupleType(List.of(PRIMITIVE_TYPE_UINT, PRIMITIVE_TYPE_BYTES));
    public static final String RESULT_VAR_NAME = "result";
    public static final String SOL_BOOL_EQUAL = "==";
    public static final String RETURNCODE_RETURN = "10000";
    public static final String RETURNCODE_NORMAL = "0";
    public static final String SOL_BOOL_NONEQUAL = "!=";
    public static final SingleVar THIS_ADDRESS = new SingleVar("address(this)");
    public static final String SOL_TRUE = "true";
    public static final String TRUSTS_CALL = "trusts";
    public static final String LOCK_CALL = "acquireLock";
    public static final String UNLOCK_CALL = "releaseLock";
    public static final String NATIVE_DECORATOR = "native";
    public static final String CLOSURABLE_DECORATOR = "closurable";
    public static final String BYPASSLOCK_CALL = "bypassLocks";
    public static final String SOL_PUBLIC_DECORATOR = "public";
    public static final String SOL_PRIVATE_DECORATOR = "internal";
    public static final String RETURNCODE_FAILURE = "9999";
    public static final String SOL_EXTERNAL_DECORATOR = "external";
    public static final String PRIMITIVE_TYPE_VOID_NAME = "void";
    public static final String PRIMITIVE_TYPE_ADDRESS_NAME = "address";

    public static final String CLOSURE_RUNTIME_DIR = "closure_runtime/";
    public static final String RUNTIME_FUNC_PRIMITIVE_ACTS_FOR = "primitiveActsFor";
    public static final String RUNTIME_FUNC_ACTS_FOR = "actsFor";
    public static final String RUNTIME_FUNC_MAKE_CLOSURE = "makeClosure";
    public static final String RUNTIME_FUNC_BIND_SLOTS = "bindSlots";
    public static final String RUNTIME_FUNC_INVOKE = "invoke";
    public static final String RUNTIME_FUNC_INVOKE_WITH = "invokeWith";
    public static final String RUNTIME_FUNC_COPY_CLOSURE = "copyClosure";
    public static final String RUNTIME_FUNC_BIND_CLOSURE = "bindClosure";

    /**
     * How a value of this type is laid out in an ABI-encoded argument
     * list, which is what decides how a closure can carry it.
     */
    public enum AbiKind { STATIC_WORD, DYNAMIC, UNSUPPORTED }

    public static AbiKind abiKind(compile.ast.Type t) {
        if (t instanceof compile.ast.FixedArrayType) {
            return AbiKind.UNSUPPORTED;
        }
        if (t instanceof compile.ast.ArrayType) {
            return AbiKind.DYNAMIC;
        }
        if (t instanceof compile.ast.PrimitiveType p) {
            String name = p.name();
            if (name.equals(PRIMITIVE_TYPE_BYTES_NAME) || name.equals("string")) {
                return AbiKind.DYNAMIC;
            }
            return AbiKind.STATIC_WORD;
        }
        return AbiKind.UNSUPPORTED;
    }

    public static String toBinOp(BinaryOperator op) {
        if (op == BinaryOperator.Add)
            return "+";
        else if (op == BinaryOperator.BitAnd)
            return "&";
        else if (op == BinaryOperator.BitOr)
            return "|";
        else if (op == BinaryOperator.BitXor)
            return "^";
        else if (op == BinaryOperator.Div)
            return "/";
        else if (op == BinaryOperator.Lshift)
            return "<<";
        else if (op == BinaryOperator.Mod)
            return "%";
        else if (op == BinaryOperator.Mult)
            return "*";
        else if (op == BinaryOperator.Pow)
            return "**";
        else if (op == BinaryOperator.Rshift)
            return ">>";
        else if (op == BinaryOperator.Sub)
            return "-";
        else
            return "unknown";
    }

    public static String toBoolOp(BoolOperator op) {
        if (op == BoolOperator.And)
            return "&&";
        else if (op == BoolOperator.Or)
            return "||";
        else
            return "unknown";
    }

    public static String toCompareOp(CompareOperator op) {
        if (op == CompareOperator.Eq)
            return "==";
        else if (op == CompareOperator.NotEq)
            return "!=";
        else if (op == CompareOperator.Lt)
            return "<";
        else if (op == CompareOperator.LtE)
            return "<=";
        else if (op == CompareOperator.Gt)
            return ">";
        else if (op == CompareOperator.GtE)
            return ">=";
        else
            return "NOTSUPPORTED";
    }

    public static String toConstant(Constant value) {
        if (value == Constant.FALSE)
            return "false";
        else if (value == Constant.TRUE)
            return "true";
        else if (value == Constant.NONE)
            return "none";
        else
            return "unknown";
    }

    public static String toUnaryOp(UnaryOperator op) {
        if (op == UnaryOperator.Invert)
            return "~";
        else if (op == UnaryOperator.Not)
            return "!";
        else if (op == UnaryOperator.UAdd)
            return "+";
        else if (op == UnaryOperator.USub)
            return "-";
        else
            return "unknown";
    }


    public static String version(String version) {
        return "pragma solidity >=" + version + ";";
    }

    /**
     * A Solidity string literal (quotes included) whose value is s. The lexer has already
     * decoded SCIF escapes, so quotes, backslashes and control characters are escaped
     * again here. Solidity only allows printable ASCII in a plain literal, so text with
     * other characters is emitted as a unicode"..." literal.
     */
    public static String solidityStringLiteral(String s) {
        StringBuilder b = new StringBuilder();
        boolean nonAscii = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default:
                    if (c < 0x20 || c == 0x7f) {
                        b.append(String.format("\\x%02x", (int) c));
                    } else {
                        if (c > 0x7f) nonAscii = true;
                        b.append(c);
                    }
            }
        }
        return (nonAscii ? "unicode\"" : "\"") + b + "\"";
    }

    public static String codeImport(String contractName) {
        return "import \"./" + contractName + ".sol\";";
    }

    public static void addLine(List<String> result, String line, int indentLevel) {
        result.add(addIndent(line, indentLevel));
    }

    public static String addIndent(String line, int indentLevel) {
        return String.join("", Collections.nCopies(indentLevel * 2, " ")) + line;
    }

    public static String decodeCall(String data, String types) {
        return "abi.decode(" + data + ", " + types + ")";
    }
    public static String encodeCall(String values) {
        return "abi.encode(" + values + ")";
    }

    public static String tupleSol(List<Expression> targets) {
        assert targets.size() > 0;
        return targets.size() == 1 ? targets.get(0).toSolCode() : targets.stream().map(
                Expression::toSolCode).collect(
                Collectors.joining(", "));
    }

    public static String argsListSol(List<Argument> arguments, boolean isLocal) {
        // T1 name1, T2 name2, ...
        return arguments.stream().map(a -> a.type().solCode(isLocal) + " " + a.name()).collect(
                Collectors.joining(", "));
    }


    public static compile.ast.Function loadRuntimeFunction(String name) {
        String resourcePath = CLOSURE_RUNTIME_DIR + name + ".sol";
        ClassLoader cl = Thread.currentThread().getContextClassLoader();
        try (java.io.InputStream in = cl.getResourceAsStream(resourcePath)) {
            if (in == null) {
                throw new IllegalStateException("Missing resource: " + resourcePath);
            }
            List<String> lines = new java.io.BufferedReader(
                    new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8))
                    .lines().collect(java.util.stream.Collectors.toList());
            return new compile.ast.VerbatimFunction(name, lines);
        } catch (IOException e) {
            throw new RuntimeException("Failed to load runtime function " + name, e);
        }
    }

    public static void writeToFile(SolNode node, File outputFile) {
        try {
            BufferedWriter writer = new BufferedWriter(new FileWriter(outputFile, true));
            for (String line: node.toSolCode(0)) {
                writer.write(line + "\n");
            }
            writer.close();
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    public static void printCode(SolNode node) {
        System.err.println(String.join("\n", node.toSolCode(0)));
    }

    public static Expression translateBuiltInFunc(Call callExp) {
        if (callExp.funcName().equals("send")) {
            return new Call("assert", List.of(new Call("payable(" + callExp.arg(0).toSolCode() + ").send", List.of(callExp.arg(1)))));
        } else if (callExp.funcName().equals("balance")) {
            return new Attr(new SingleVar(callExp.arg(0).toSolCode()), "balance");
        } else {
            return callExp;
        }
    }

    public static void addBuiltInVars(boolean isPublic, List<Statement> statements, CompileEnv code) {
        String varName;
        Type varType;
        // address sender = msg.sender
        varType = new PrimitiveType("address");
        varName = typecheck.Utils.LABEL_SENDER;
        VarDec senderDec = new VarDec(varType, varName, new Literal("msg.sender"));
        code.addLocalVar(varName, varType);
        statements.add(senderDec);
        // uint value = msg.value
        if (isPublic) {
            varType = new PrimitiveType("uint");
            varName = typecheck.Utils.LABEL_PAYVALUE;
            VarDec valueDec = new VarDec(varType, varName, new Literal("msg.value"));
            code.addLocalVar(varName, varType);
            statements.add(valueDec);
        }
    }

    public static List<String> genStatsLines(CompileEnv env) {
        List<String> result = new ArrayList<>();
        int endorseCount = env.endorseCount();
        int dynamicCallCount = env.dynamicCallCount();
        result.add("// endorse: " + endorseCount + ", dynamic calls: " + dynamicCallCount);
        return result;
    }
}