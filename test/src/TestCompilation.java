import static org.junit.jupiter.api.Assertions.*;

import ast.SourceFile;
import java.io.File;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.nio.file.Files;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

public class TestCompilation {
    boolean m_debug = true;

    /** String literals and revert messages are re-escaped for Solidity. */
    @Test
    void testSolidityStringLiteral() {
        assertEquals("\"Uniswap V2\"", compile.Utils.solidityStringLiteral("Uniswap V2"));
        assertEquals("\"say \\\"hi\\\"\"", compile.Utils.solidityStringLiteral("say \"hi\""));
        assertEquals("\"a\\\\b\"", compile.Utils.solidityStringLiteral("a\\b"));
        assertEquals("\"line\\n\"", compile.Utils.solidityStringLiteral("line\n"));
        assertEquals("\"\\x01\"", compile.Utils.solidityStringLiteral("\u0001"));
        assertEquals("unicode\"caf\u00e9\"", compile.Utils.solidityStringLiteral("caf\u00e9"));
        assertEquals("\"\"", compile.Utils.solidityStringLiteral(""));
    }

    /** Type-check a test contract and return the Solidity it compiles to. */
    private String compileToSolidity(String contractName) throws Exception {
        String inputFilePath = contractName + ".scif";
        URL input = ClassLoader.getSystemResource(inputFilePath);
        assertNotNull(input, inputFilePath + " must be on the test classpath");
        List<File> files = new ArrayList<>();
        files.add(new File(input.getFile()));
        List<SourceFile> roots = Preprocessor.preprocess(files);
        assertNotNull(roots, contractName);
        assertTrue(TypeChecker.regularTypecheck(roots, m_debug),
                "expected " + contractName + " to regular-typecheck");
        assertTrue(TypeChecker.ifcTypecheck(roots, m_debug),
                "expected " + contractName + " to IFC-typecheck");
        List<SourceFile> fileRoots = new ArrayList<>();
        for (SourceFile r : roots) {
            if (r.getSourceFilePath().equals(input.getPath())) {
                fileRoots.add(r);
            }
        }
        File outputFile = File.createTempFile("tmp", "sol");
        outputFile.deleteOnExit();
        SolCompiler.compile(fileRoots, outputFile);
        return java.nio.file.Files.readString(outputFile.toPath());
    }

    /**
     * The Solidity-style declarations (function f(...) public returns (...)) build the
     * same methods as the older form: both versions of the contract compile identically.
     */
    @Test
    void testFunctionSyntaxMatchesOldForm() throws Exception {
        String newForm = compileToSolidity("basic/FunctionSyntax");
        String oldForm = compileToSolidity("basic/FunctionSyntax_OldForm")
                .replace("FunctionSyntax_OldForm", "FunctionSyntax");
        assertEquals(oldForm, newForm);
    }

    /** Several return values compile to a Solidity tuple return. */
    @Test
    void testMultiReturnEmitsTuple() throws Exception {
        String sol = compileToSolidity("basic/MultiReturn");
        assertTrue(sol.contains("returns (uint256, uint256, uint256)"),
                "expected getReserves to declare three uint256 return values");
        assertTrue(sol.contains("return (_reserve0, _reserve1, _blockTimestampLast);"),
                "expected getReserves to return all three values");
        assertTrue(sol.contains("returns (uint256, bool, address)"),
                "expected mixed return types to be kept in order");
    }

    /** A dependent map indexed by `this` must index by address(this) in Solidity. */
    @Test
    void testMapIndexThisEmitsAddress() throws Exception {
        String sol = compileToSolidity("basic/MapIndexThis");
        assertTrue(sol.contains("_balanceOf[address(this)]"),
                "expected _balanceOf[address(this)] in the generated Solidity");
        assertFalse(sol.contains("_balanceOf[this]"),
                "generated Solidity must not index an address map with the contract itself");
    }

    /** Casts between address and uint go through uint160, as Solidity >= 0.8 requires. */
    @Test
    void testCastAddressUintUsesUint160() throws Exception {
        String sol = compileToSolidity("basic/CastAddressUint");
        assertTrue(sol.contains("uint(uint160(a))") && sol.contains("uint(uint160(b))"),
                "expected uint(a) to compile to uint(uint160(a))");
        assertTrue(sol.contains("address(uint160(n))"),
                "expected address(n) to compile to address(uint160(n))");
        assertFalse(sol.contains("uint(a)"),
                "generated Solidity must not convert an address straight to uint");
    }

    @ParameterizedTest
    @ValueSource(strings = {
//            "applications/Uniswap_ERC20_noe",
//            "applications/Uniswap_ERC777_noe",
            "basic/StructEx04",
            "basic/StructEx03",
            "basic/StructEx02",
            "basic/StructEx01",
            "basic/ClosureFieldSmoke",
            "basic/ClosurableEntrySmoke",
            "basic/ClosureCreateSmoke",
            "basic/ClosureInvokeArgsSmoke",
            "basic/ClosureInvokeBinderSmoke",
            "basic/ClosureDynArgSmoke",
            "basic/ClosureBindSmoke",
            "basic/ClosureTargetSmoke",
            "basic/IRouterClosureCompile",
            "applications/EthCrossChainManager",
            "applications/HODLWallet",
            "applications/SysEscrow",
//            "applications/Uniswap_ERC20",
//            "applications/Uniswap_ERC777",
            "applications/Dexible",
            "applications/KoET",
            "applications/ERC20_depmap",
            "applications/ERC20_nodepmap",
            "applications/ERC20_depmap_noe",
//            "examples/DeployToken02", TODO
            "basic/DependentMap",
            "basic/EmptyContract",
            "basic/EmptyContract2",
            "basic/IntegerLiterals",
            "basic/BytesLength",
            "basic/StringLiterals",
            "basic/MapIndexThis",
            "basic/FunctionSyntax",
            "basic/FunctionSyntax_OldForm",
            "basic/MultiReturn",
            "basic/ExceptionThrowAndCatch",
            "basic/EndroseIf",
            "ifcTypechecking/Wallet_lock_exception",
            // "examples/ERC20",
            "examples/SimpleStorage",
            "examples/DeployToken",
            "multiContract/importTest/import1",
            "multiContract/DexibleWithEvents",
    })
    void testPositive(String contractName) throws Exception {
        compile(contractName);
    }

    /**
     * The body of a try statement is compiled into a separate method, which must receive
     * the local variables the body reads. Each contract has one such method, which must
     * have the given parameters, separated by semicolons.
     */
    @ParameterizedTest
    @CsvSource({
            "basic/NewInTry, uint256 a; uint256 b",
            "basic/CallInTry, ICrossThrower y",
    })
    void testTryBodyReceivesLocals(String contractName, String params) throws Exception {
        String sol = compile(contractName);
        Matcher m = Pattern.compile("function __tmpvar\\d+\\(([^)]*)\\)").matcher(sol);
        assertTrue(m.find(), "no method for the try body");
        for (String param : params.split(";")) {
            assertTrue(m.group(1).contains(param.trim()),
                    "the method for the try body does not receive " + param.trim() + ": "
                            + m.group(1));
        }
        assertFalse(m.find(), "more than one method for a try body");
    }

    /**
     * Type-checks the contract in {@code contractName}.scif and compiles it to Solidity,
     * returning the Solidity source; fails the test if it does not type-check.
     */
    private String compile(String contractName) throws Exception {
        File logDir = new File("./.scif");
        logDir.mkdirs();
        String inputFilePath = contractName + ".scif";
        URL input = ClassLoader.getSystemResource(inputFilePath);
        System.out.println(inputFilePath + ": " + input);
        List<File> files = new ArrayList<>();
        files.add(new File(input.getFile()));

        List<SourceFile> roots = Preprocessor.preprocess(files);
        assertNotNull(roots, contractName);
        assertTrue(TypeChecker.regularTypecheck(roots, m_debug),
                "expected " + contractName + " to regular-typecheck");
        System.out.println("\nInformation Flow Typechecking:");
        assertTrue(TypeChecker.ifcTypecheck(roots, m_debug),
                "expected " + contractName + " to IFC-typecheck");

        List<SourceFile> fileRoots = new ArrayList<>();
        for (SourceFile r : roots) {
            if (r.getSourceFilePath().equals(input.getPath())) {
                fileRoots.add(r);
            }
        }
        assertFalse(fileRoots.isEmpty(), "root not found for " + input.getPath());

        File outputFile = File.createTempFile("tmp", "sol");
        outputFile.deleteOnExit();
        SolCompiler.compile(fileRoots, outputFile);
        String dump = System.getenv("SCIF_SOL_DUMP_DIR");
        if (dump != null) {
            java.nio.file.Files.copy(outputFile.toPath(),
                    java.nio.file.Path.of(dump,
                            contractName.replace('/', '_') + ".sol"),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        return Files.readString(outputFile.toPath());
    }

    /**
     * Shapes that typecheck but have no code generation yet must stop
     * with an explicit error, rather than emit Solidity that only solc
     * will reject.
     */
    @ParameterizedTest
    @ValueSource(strings = {
            "basic/ClosureNonVoidGated",
    })
    void testUnsupportedCodegen(String contractName) throws Exception {
        String inputFilePath = contractName + ".scif";
        URL input = ClassLoader.getSystemResource(inputFilePath);
        List<File> files = new ArrayList<>();
        files.add(new File(input.getFile()));

        List<SourceFile> roots = Preprocessor.preprocess(files);
        assertNotNull(roots, contractName);
        assertTrue(TypeChecker.regularTypecheck(roots, m_debug),
                "expected " + contractName + " to regular-typecheck");
        assertTrue(TypeChecker.ifcTypecheck(roots, m_debug),
                "expected " + contractName + " to IFC-typecheck");

        List<SourceFile> fileRoots = new ArrayList<>();
        for (SourceFile r : roots) {
            if (r.getSourceFilePath().equals(input.getPath())) {
                fileRoots.add(r);
            }
        }
        File outputFile = File.createTempFile("tmp", "sol");
        outputFile.deleteOnExit();
        assertThrows(UnsupportedOperationException.class,
                () -> SolCompiler.compile(fileRoots, outputFile),
                "expected " + contractName + " to be rejected by code generation");
    }
}
