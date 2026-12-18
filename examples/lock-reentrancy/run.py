#!/usr/bin/env python3
"""
Shows the lock(this) reentrancy bug in the Solidity SCIF generated before the fix
to src/compile/CompileEnv.java line 663, and that the fix stops it.

    uniswapv2/scripts/.venv/bin/python examples/lock-reentrancy/run.py                # as the current compiler generates it
    uniswapv2/scripts/.venv/bin/python examples/lock-reentrancy/run.py --broken-lock  # with the bug, as before the fix
    uniswapv2/scripts/.venv/bin/python examples/lock-reentrancy/run.py --fixed-lock   # with the fix

Compiles Vault.scif with SCIF and Attack.sol with solc, deploys them on a fresh
anvil chain, and has an attacker with 1 token try to drain a vault holding 10.
--broken-lock and --fixed-lock rewrite the generated lock check to the buggy
bypassLocks(address(this)) or the fixed bypassLocks(sender) form before running,
so both can be shown whichever compiler is installed.
Needs anvil and solc (the uniswapv2/scripts setup installs both) and web3.
"""

import json
import re
import subprocess
import sys
import tempfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parent.parent
sys.path.insert(0, str(REPO / "uniswapv2" / "scripts"))
from build import find_solc                      # noqa: E402
from uniswap_v2 import _free_port, _start_anvil  # noqa: E402
from web3 import Web3                            # noqa: E402

E18 = 10**18
BROKEN_CHECK = "bypassLocks(address(this)) || trusts(address(this), sender)"
FIXED_CHECK = "bypassLocks(sender) || trusts(address(this), sender)"


def scif(source: str, out: Path) -> None:
    proc = subprocess.run([str(REPO / "scif"), "-c", str(HERE / source), "-o", str(out)],
                          cwd=REPO, capture_output=True, text=True)
    if not out.exists() or out.stat().st_size == 0:   # SCIF exits 0 even when it rejects
        sys.exit(f"SCIF rejected {source}:\n{proc.stdout}{proc.stderr}")


def hashed(sol: Path, plain: str) -> str:
    return re.search(rf"function ({plain}_[0-9a-f]{{64}})\(", sol.read_text()).group(1)


def build(out: Path, force: str | None) -> dict:
    print("Compiling Vault.scif with SCIF ...")
    scif("IToken.scif", out / "IToken.sol")
    scif("Vault.scif", out / "Vault.sol")
    vault_sol = out / "Vault.sol"
    text = vault_sol.read_text()
    generated = BROKEN_CHECK if BROKEN_CHECK in text else FIXED_CHECK
    if generated not in text:
        sys.exit("the generated lock check is neither the broken nor the fixed form; update run.py")
    print(f"  SCIF generated ({'broken' if generated == BROKEN_CHECK else 'fixed'}):  assert({generated})")
    if force:
        wanted = BROKEN_CHECK if force == "broken" else FIXED_CHECK
        vault_sol.write_text(text.replace(generated, wanted))
        print(f"  --{force}-lock, now:       assert({wanted})")

    names = {"TRANSFER": hashed(out / "IToken.sol", "transfer"),
             "TOKENS_RECEIVED": hashed(vault_sol, "tokensReceived"),
             "WITHDRAW_ALL": hashed(vault_sol, "withdrawAll")}
    attack = (HERE / "Attack.sol").read_text()
    for placeholder, name in names.items():
        attack = attack.replace(placeholder, name)
    (out / "Attack.sol").write_text(attack)

    print("Compiling with solc ...")
    proc = subprocess.run([find_solc(), "--combined-json", "abi,bin", "Vault.sol", "Attack.sol"],
                          cwd=out, capture_output=True, text=True)
    if proc.returncode != 0:
        sys.exit(proc.stderr)
    contracts = json.loads(proc.stdout)["contracts"]
    artifacts = {key.split(":")[-1]: data for key, data in contracts.items()}
    return {"artifacts": artifacts, "names": names}


def main() -> None:
    force = "broken" if "--broken-lock" in sys.argv[1:] else "fixed" if "--fixed-lock" in sys.argv[1:] else None
    with tempfile.TemporaryDirectory() as tmp:
        built = build(Path(tmp), force)
    art, names = built["artifacts"], built["names"]

    port = _free_port()
    _start_anvil(port)
    w3 = Web3(Web3.HTTPProvider(f"http://127.0.0.1:{port}"))
    victim = w3.eth.accounts[0]

    def deploy(name, *args):
        a = art[name]
        abi = a["abi"] if isinstance(a["abi"], list) else json.loads(a["abi"])
        tx = w3.eth.contract(abi=abi, bytecode=a["bin"]).constructor(*args).transact({"from": victim})
        address = w3.eth.wait_for_transaction_receipt(tx).contractAddress
        return w3.eth.contract(address=address, abi=abi)

    def send(fn, *args):
        receipt = w3.eth.wait_for_transaction_receipt(fn(*args).transact({"from": victim}))
        if receipt.status != 1:
            sys.exit("transaction reverted")

    token = deploy("HookToken", 100 * E18)
    vault = deploy("Vault", token.address)
    attacker = deploy("Attacker", token.address, vault.address)
    transfer = token.functions[names["TRANSFER"]]

    send(transfer, vault.address, 9 * E18)        # other users' deposits
    send(transfer, attacker.address, 1 * E18)     # the attacker's own token

    def show(when):
        held = token.functions.balanceOf(vault.address).call() / E18
        has = token.functions.balanceOf(attacker.address).call() / E18
        print(f"  {when:<7} vault holds {held:>4.0f}, attacker holds {has:>4.0f}")

    print("\nThe vault holds 9 tokens for other users; the attacker deposits 1 and calls withdrawAll:")
    show("before")
    send(attacker.functions.attack)
    show("after")
    reentered = attacker.functions.reentered().call()
    blocked = attacker.functions.blocked().call()
    print(f"  re-entrant calls into withdrawAll that got in: {reentered}"
          + ("; the vault refused the next one" if blocked else ""))
    if reentered:
        print("\nlock(this) did not stop reentrancy: the attacker took the other users' deposits.")
    else:
        print("\nThe lock refused the re-entrant call: the attacker got back only its own deposit.")


if __name__ == "__main__":
    main()
