# Interacting with the SCIF port of Uniswap V2

Scripts that compile the port, deploy it to a local test chain, and run it.

| File | What it does |
|---|---|
| `build.py` | SCIF → Solidity → `solc` (via-IR + optimizer) → `build/artifacts.json` (ABIs, bytecode, storage layouts) |
| `uniswap_v2.py` | Library: `Chain` (local node), `ScifContract` (call methods by their SCIF names), `Pool` (add/remove liquidity, swap) |
| `demo.py` | A scenario that checks V2's key guarantees and plots the results into `plots/` |
| `tests.py` | Security-sweep tests in three sections: bugs neither compiler catches (runtime tests), bugs SCIF rejects and Solidity compiles (compile-rejection tests on buggy copies), and bugs V2 prevents and the port doesn't (they fail today) |
| `contracts/TestToken.scif` | A test ERC-20 that implements `IERC20` exactly as the pair sees tokens |

## Setup (once)

Requires Foundry (`anvil`, `solc` via `svm`) and Python 3.

```bash
python3 -m venv uniswapv2/scripts/.venv
uniswapv2/scripts/.venv/bin/pip install web3 matplotlib
```

## Run

```bash
python3 uniswapv2/scripts/build.py
uniswapv2/scripts/.venv/bin/python uniswapv2/scripts/demo.py          # add --show to open the plots
uniswapv2/scripts/.venv/bin/python uniswapv2/scripts/tests.py         # or name tests to run only those
```

Each run starts its own private `anvil` on a free port and stops it when done, so runs never
interfere. To use a node you started yourself, pass its URL: `Chain("http://127.0.0.1:8545")`.
To experiment interactively:

```bash
cd uniswapv2/scripts && .venv/bin/python -i uniswap_v2.py
```
```python
chain = Chain()
a = chain.deploy("TestToken", 10**6 * E18); b = chain.deploy("TestToken", 10**6 * E18)
pool = Pool.create(chain, a, b)
pool.add_liquidity(1000 * E18, 1000 * E18)
pool.swap_exact_in(pool.token0, 10 * E18)
pool.state()
```

## How it works around the port's current gaps

- **Hashed method names.** SCIF compiles public methods as `name_<hash of the labelled signature>`.
  `ScifContract` maps `"swap"` to `swap_…` using the ABI, so scripts use the normal names.
- **Labels are part of the name.** A call only reaches a method whose *labels* match the caller's
  interface. The pair calls tokens through `IERC20`, whose labels differ from `UniswapV2ERC20`'s, so
  the pair cannot call a `UniswapV2ERC20` token (the call reverts with no message). `TestToken`
  therefore `implements IERC20`, which makes the compiler check the labels match.
- **The real factory.** Pools are created by the port's own `UniswapV2Factory`, deployed with the
  deployer as `feeToSetter`. (Its token sort, `uint(token1) < uint(token0)`, needs the compiler fix
  that generates `uint(uint160(…))` for an address; older compilers emit code `solc` rejects.)
- **Few getters.** The pair has `getReserves()` but none of V2's other getters (`price0CumulativeLast`,
  `kLast`, …), so `Pool.state()` reads the reserves, price accumulators and `kLast` directly from storage.
- **Stack too deep.** `mint` only compiles with `solc --via-ir`, which `build.py` uses.
