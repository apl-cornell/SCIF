#!/usr/bin/env python3
"""
Tests for the SCIF port of Uniswap V2 core, run on a local chain (anvil).

    python3 uniswapv2/scripts/build.py
    uniswapv2/scripts/.venv/bin/python uniswapv2/scripts/tests.py [name ...]

Three sections, one per kind of bug found in the security sweep:

  1. Neither compiler catches: the buggy code compiles in both Solidity and SCIF,
     so only these runtime tests find it (fee amounts, burn ordering, the
     allowance key in transferFrom, invariants over random sequences).
  2. SCIF catches, Solidity doesn't: forgetting an access check (a missing
     require in Solidity) compiles in Solidity, but SCIF rejects it. These tests
     write the buggy version (a "mutant") to a temporary folder and check that
     SCIF refuses to compile it. They do not need anvil.
  3. Solidity catches, SCIF doesn't: V2 prevents these at runtime or through its
     types, and the port does not (reentrancy lock, uint112 reserves, timestamp
     wrap, rejecting ETH). These fail on the port today.

Every runtime test checks the behaviour of the real V2 contracts, so a failure
means the port differs from V2. Each starts its own anvil, so tests never affect
each other. Pass test names to run only those.
"""

import math
import random
import shutil
import subprocess
import sys
import tempfile
import traceback
from pathlib import Path

from uniswap_v2 import E18, MINIMUM_LIQUIDITY, Chain, Pool, Reverted

ZERO = "0x0000000000000000000000000000000000000000"
SUPPLY = 1_000_000 * E18

PORT = Path(__file__).resolve().parent.parent      # uniswapv2/
REPO = PORT.parent                                  # the SCIF repository root (contains ./scif)


class Failed(Exception):
    pass


def check(condition: bool, message: str) -> None:
    if not condition:
        raise Failed(message)
    print(f"    ok: {message}")


# ----------------------------------------------------------------------- helpers

def new_pool(chain: Chain, token_a=None, token_b=None, fee_to=None):
    """Two tokens, a factory and their pair. fee_to turns the protocol fee on."""
    token_a = token_a or chain.deploy("TestToken", SUPPLY)
    token_b = token_b or chain.deploy("TestToken", SUPPLY)
    factory = chain.deploy("UniswapV2Factory", chain.deployer)   # the deployer is feeToSetter
    if fee_to:
        factory.send("setFeeTo", fee_to)
    return Pool.create(chain, token_a, token_b, factory=factory), factory


def expected_fee(total_supply: int, reserve0: int, reserve1: int, k_last: int) -> int:
    """V2's _mintFee, in Python: LP tokens minted to feeTo (0 if none)."""
    if k_last == 0:
        return 0
    root_k, root_k_last = math.isqrt(reserve0 * reserve1), math.isqrt(k_last)
    if root_k <= root_k_last:
        return 0
    return total_supply * (root_k - root_k_last) // (root_k * 5 + root_k_last)


def some_swaps(pool: Pool, chain: Chain, n: int = 4, amount: int = 50 * E18) -> None:
    """Swaps in alternating directions, so the 0.3% fee grows k."""
    for i in range(n):
        chain.advance_time(60)
        pool.swap_exact_in(pool.token0 if i % 2 == 0 else pool.token1, amount)


def reverts(action) -> str | None:
    """Run action; return the revert message if it reverted, else None."""
    try:
        action()
    except Reverted as e:
        return str(e)
    return None


def scif_compiles(port: Path, source: str) -> tuple[bool, list[str]]:
    """Compile port/source with SCIF; return (compiled, SCIF's error lines)."""
    out = port / "out.sol"
    out.unlink(missing_ok=True)                     # SCIF exits 0 even when it rejects
    proc = subprocess.run([str(REPO / "scif"), "-c", str(port / source), "-o", str(out)],
                          cwd=REPO, capture_output=True, text=True)
    errors = [l for l in (proc.stdout + proc.stderr).splitlines()
              if l.split(".")[0].isdigit() or "Constraint violated" in l or "rror" in l]
    return out.exists() and out.stat().st_size > 0, errors


def check_scif_rejects(source: str, old: str | None, new: str) -> None:
    """Copy the port to a temporary folder, replace old with new in source (the
    bug), and check that SCIF compiles the copy before the change but not after.
    With old=None, new is added as a method at the end of the contract."""
    with tempfile.TemporaryDirectory() as tmp:
        port = Path(tmp) / "uniswapv2"
        shutil.copytree(PORT, port, ignore=shutil.ignore_patterns(
            "scripts", ".venv", "build", "__pycache__", "plots"))
        compiled, errors = scif_compiles(port, source)
        if not compiled:
            raise Failed(f"{source} does not compile even without the bug:\n      "
                         + "\n      ".join(errors[:4]))
        text = (port / source).read_text()
        if old is None:
            end = text.rstrip().rindex("}")            # the contract's closing brace
            text = text[:end] + "\n    " + new + "\n" + text[end:]
        elif text.count(old) != 1:
            raise Failed(f"the code this test changes is no longer in {source} exactly once:\n{old}")
        else:
            text = text.replace(old, new)
        (port / source).write_text(text)
        compiled, errors = scif_compiles(port, source)
        for line in errors[:2]:
            print(f"    scif: {line}")
        check(not compiled, "SCIF rejects the buggy version")


# ------------------------------------------- 1. neither compiler catches (runtime)

def test_fee_minted_exactly():
    """With the fee on, the next mint pays feeTo exactly V2's _mintFee amount,
    worth 1/6 of the growth in sqrt(k) since the last liquidity event."""
    chain = Chain()
    fee_to = chain.accounts[5]
    pool, _ = new_pool(chain, fee_to=fee_to)

    pool.add_liquidity(1_000 * E18, 1_000 * E18)
    s = pool.state()
    check(pool.lp_balance(fee_to) == 0, "no fee on the first deposit (kLast was 0)")
    check(s.k_last == s.reserve0 * s.reserve1, "kLast recorded after the first deposit")

    some_swaps(pool, chain)
    s = pool.state()
    fee = expected_fee(s.total_supply, s.reserve0, s.reserve1, s.k_last)
    check(fee > 0, f"swaps grew sqrt(k), so a fee is due ({fee} LP units)")

    pool.add_liquidity(10 * E18, 10 * E18)
    check(pool.lp_balance(fee_to) == fee, "feeTo received exactly V2's fee")

    # The fee is worth 1/6 of the growth in sqrt(k) (up to rounding down).
    root_k, root_k_last = math.isqrt(s.reserve0 * s.reserve1), math.isqrt(s.k_last)
    share = fee * root_k / (s.total_supply + fee)
    check(abs(share / ((root_k - root_k_last) / 6) - 1) < 1e-9, "the fee is 1/6 of the growth in sqrt(k)")

    after = pool.state()
    check(after.k_last == after.reserve0 * after.reserve1, "kLast updated after the mint")


def test_fee_off_and_on():
    """Off: no fee and kLast stays 0. Turning it off resets kLast, so turning it
    back on later charges nothing for the time it was off."""
    chain = Chain()
    fee_to = chain.accounts[5]
    pool, factory = new_pool(chain)

    pool.add_liquidity(1_000 * E18, 1_000 * E18)
    some_swaps(pool, chain)
    pool.add_liquidity(10 * E18, 10 * E18)
    check(pool.state().k_last == 0, "fee off: kLast stays 0")
    check(pool.lp_balance(fee_to) == 0, "fee off: nothing minted")

    factory.send("setFeeTo", fee_to)
    some_swaps(pool, chain)
    pool.add_liquidity(10 * E18, 10 * E18)
    check(pool.lp_balance(fee_to) == 0, "fee just turned on: no fee for the time it was off")
    check(pool.state().k_last != 0, "fee on: kLast recorded")

    factory.send("setFeeTo", ZERO)
    some_swaps(pool, chain)
    pool.add_liquidity(10 * E18, 10 * E18)
    check(pool.state().k_last == 0, "fee turned off: kLast reset to 0")

    factory.send("setFeeTo", fee_to)
    some_swaps(pool, chain)
    pool.add_liquidity(10 * E18, 10 * E18)
    check(pool.lp_balance(fee_to) == 0, "fee back on: nothing charged retroactively")


def test_burn_pays_against_supply_after_fee():
    """Regression test for the ordering bug: burn must read totalSupply after
    _mintFee, so the burner's share is diluted by the fee like everyone else's."""
    chain = Chain()
    fee_to = chain.accounts[5]
    pool, _ = new_pool(chain, fee_to=fee_to)

    pool.add_liquidity(1_000 * E18, 1_000 * E18)
    some_swaps(pool, chain)
    s = pool.state()
    fee = expected_fee(s.total_supply, s.reserve0, s.reserve1, s.k_last)
    lp = pool.lp_balance() // 2

    correct = (lp * s.reserve0 // (s.total_supply + fee), lp * s.reserve1 // (s.total_supply + fee))
    stale = (lp * s.reserve0 // s.total_supply, lp * s.reserve1 // s.total_supply)
    got = pool.remove_liquidity(lp)
    print(f"    paid {got}; correct {correct}; with the stale supply it would be {stale}")
    check(got == correct, "burn paid out against the supply after the fee")
    check(pool.lp_balance(fee_to) == fee, "feeTo received the fee during the burn")


def test_transfer_from_spends_spender_allowance():
    """transferFrom must spend allowance[from][sender], the spender's. Writing
    allowance[from][to] instead compiles in both languages: SCIF's endorse-when
    checks the condition at runtime but does not tie it to the code it guards."""
    chain = Chain()
    owner, spender, recipient = chain.accounts[:3]
    pool, _ = new_pool(chain)
    pool.add_liquidity(1_000 * E18, 1_000 * E18, sender=owner)

    pool.pair.send("approve", spender, 100 * E18, sender=owner)
    failed = reverts(lambda: pool.pair.send("transferFrom", owner, recipient, 40 * E18, sender=spender))
    if failed:
        print(f"    {failed}")
    check(failed is None, "the spender could spend its allowance")
    check(pool.lp_balance(recipient) == 40 * E18, "the recipient received the LP tokens")
    check(pool.pair.call("allowance", owner, spender, sender=owner) == 60 * E18,
          "the spender's allowance went down by the amount spent")
    check(pool.pair.call("allowance", owner, recipient, sender=owner) == 0,
          "the recipient's allowance was not touched")
    check(reverts(lambda: pool.pair.send("transferFrom", owner, recipient, 61 * E18, sender=spender))
          is not None, "spending more than what is left is rejected")


def test_random_sequence_invariants():
    """Random adds, removes and swaps by three accounts, with the fee on. After
    every step: reserves equal balances, and LP balances add up to totalSupply.
    Across every swap, k does not decrease."""
    chain = Chain()
    rng = random.Random(1)
    users = chain.accounts[:3]
    fee_to = chain.accounts[5]
    pool, _ = new_pool(chain, fee_to=fee_to)
    for t in (pool.token0, pool.token1):
        for u in users[1:]:
            t.send("transfer", u, 100_000 * E18)
    pool.add_liquidity(1_000 * E18, 1_000 * E18, sender=users[0])

    holders = users + [fee_to, ZERO, pool.pair.address]
    for step in range(30):
        chain.advance_time(30)
        user = rng.choice(users)
        op = rng.choice(["swap", "swap", "add", "remove"])
        before = pool.state()
        if op == "swap":
            token = rng.choice([pool.token0, pool.token1])
            pool.swap_exact_in(token, rng.randint(1, 50) * E18, sender=user)
            check(pool.state().k >= before.k, f"step {step}: k did not decrease in a swap")
        elif op == "add":
            a0 = rng.randint(1, 100) * E18
            a1 = a0 * before.reserve1 // before.reserve0 + 1
            pool.add_liquidity(a0, a1, sender=user)
        else:
            amount = pool.lp_balance(user) * rng.randint(1, 100) // 100
            if amount == 0:
                continue
            pool.remove_liquidity(amount, sender=user)

        s = pool.state()
        b0 = pool.token0.call("balanceOf", pool.pair.address)
        b1 = pool.token1.call("balanceOf", pool.pair.address)
        check(s.reserve0 == b0 and s.reserve1 == b1, f"step {step} ({op}): reserves equal balances")
        lp_sum = sum(pool.lp_balance(h) for h in holders)
        check(lp_sum == s.total_supply, f"step {step} ({op}): LP balances add up to totalSupply")
    check(pool.lp_balance(ZERO) == MINIMUM_LIQUIDITY, "MINIMUM_LIQUIDITY stays locked at address(0)")


# ---------------------------- 2. SCIF catches, Solidity doesn't (compile-time)
#
# Each test is a missing access check. In V2 the check is a require; deleting it
# still compiles in Solidity. In the port the check is a label or an endorse-when;
# dropping it leaves the default {sender} labels, which cannot write {this} state.

def test_scif_rejects_approve_for_another_owner():
    """A public function that sets an allowance on someone else's behalf.
    Solidity compiles: function approveFor(address owner, address spender, uint v)
    external { _approve(owner, spender, v); }"""
    check_scif_rejects(
        "UniswapV2ERC20.scif", None,
        "public bool approveFor(address owner, address spender, uint _value){"
        " _approve(owner, spender, _value); return true; }")


def test_scif_rejects_transfer_from_without_allowance():
    """transferFrom that moves anyone's tokens without checking the allowance.
    Solidity compiles: function transferFrom(address from, address to, uint v)
    external returns (bool) { _transfer(from, to, v); return true; }"""
    check_scif_rejects(
        "UniswapV2ERC20.scif", None,
        "public bool transferFromUnchecked(address from, address to, uint _value){"
        " _transfer(from, to, _value); return true; }")


def test_scif_rejects_transfer_with_swapped_arguments():
    """transfer that moves tokens from the recipient to the caller, so anyone can
    take anyone's LP tokens. Solidity compiles:
    function transfer(address to, uint v) external returns (bool) { _transfer(to, msg.sender, v); ... }
    SCIF rejects it only if _transfer's labels tie the balance to its owner ({from})."""
    check_scif_rejects(
        "UniswapV2ERC20.scif",
        "_transfer(sender, to, _value);",
        "_transfer(to, sender, _value);")


def test_scif_rejects_public_mint():
    """Anyone can mint LP tokens. Solidity compiles:
    function mintTo(address to, uint v) external { _mint(to, v); }"""
    check_scif_rejects(
        "UniswapV2ERC20.scif", None,
        "public void mintTo(address to, uint _value){ _mint(to, _value); }")


def test_scif_rejects_initialize_without_factory_check():
    """Anyone can set the pair's tokens. Solidity compiles V2's initialize with
    require(msg.sender == factory, 'UniswapV2: FORBIDDEN') deleted."""
    check_scif_rejects(
        "UniswapV2Pair.scif",
        "public void initialize{factory}(",
        "public void initialize(")


def test_scif_rejects_set_fee_to_without_setter_check():
    """Anyone can redirect the protocol fee. Solidity compiles V2's setFeeTo with
    require(msg.sender == feeToSetter, 'UniswapV2: FORBIDDEN') deleted."""
    check_scif_rejects(
        "UniswapV2Factory.scif",
        "        endorse(newFeeTo, sender -> this) when (sender == _feeToSetter) {\n"
        "            _feeTo = newFeeTo;\n"
        "        } else {\n"
        "            revert \"UniswapV2: FORBIDDEN\";\n"
        "        }",
        "        _feeTo = newFeeTo;")


# ---------------------------- 3. Solidity catches, SCIF doesn't (fail on the port)

def test_lock_blocks_reentry():
    """V2's lock stops a recipient re-entering the pair from a token hook
    (ERC-777 style; the 2020 imBTC loss on V1 was this). The token is honest: the
    re-entry comes from the swap's recipient, which the caller chooses."""
    chain = Chain()
    hook_token = chain.deploy("HookToken", SUPPLY)
    pool, _ = new_pool(chain, token_a=hook_token)
    pool.add_liquidity(1_000 * E18, 1_000 * E18)

    attacker = chain.deploy("Reenterer", pool.pair.address)
    hook_token.send("setHookTarget", attacker.address)

    # Sell the plain token for HookToken, delivered to the attacker contract.
    plain = pool.token1 if pool.token0 is hook_token else pool.token0
    out = pool.quote_out(plain, 10 * E18)
    plain.send("transfer", pool.pair.address, 10 * E18)
    amount0_out, amount1_out = (out, 0) if pool.token0 is hook_token else (0, out)
    pool.pair.send("swap", amount0_out, amount1_out, attacker.address, b"")

    check(attacker.call("tried"), "the hook ran during the pair's transfer")
    check(not attacker.call("reentered"), "the re-entrant call into the pair was rejected by the lock")


def test_reserves_bounded_by_uint112():
    """V2's _update rejects balances above 2**112 (UniswapV2: OVERFLOW), so sync()
    cannot adopt a huge donation; skim() can then return the excess. Without the
    bound, products like liquidity * balance overflow and revert, locking the pool."""
    chain = Chain()
    big = chain.deploy("TestToken", 2**220)
    pool, _ = new_pool(chain, token_a=big)
    pool.add_liquidity(1_000 * E18, 1_000 * E18)

    big.send("transfer", pool.pair.address, 2**200)          # a donation, by anyone
    message = reverts(lambda: pool.pair.send("sync"))
    if message is None:
        # Not V2's behaviour: show what it leads to before failing.
        lp = pool.lp_balance()
        burn = reverts(lambda: pool.remove_liquidity(lp))
        print(f"    sync() accepted reserves above 2**112; removing all liquidity now: "
              f"{'reverts: ' + burn if burn else 'works'}")
    check(message is not None, "sync() rejected a balance above 2**112")


def test_timestamp_wraps():
    """V2 computes timeElapsed in uint32 and lets it wrap, so the pair keeps
    working when block.timestamp passes 2**32 (in 2106)."""
    chain = Chain()
    pool, _ = new_pool(chain)
    pool.add_liquidity(1_000 * E18, 1_000 * E18)

    set_next = lambda ts: chain.w3.provider.make_request("evm_setNextBlockTimestamp", [ts])
    set_next(2**32 - 100)
    pool.swap_exact_in(pool.token0, 10 * E18)               # blockTimestampLast = 2**32 - 100
    set_next(2**32 + 100)
    message = reverts(lambda: pool.swap_exact_in(pool.token1, 10 * E18))
    if message:
        print(f"    {message}")
    check(message is None, "a swap after the uint32 timestamp wraps still works")


def test_rejects_eth():
    """V2's functions are not payable, so ETH sent to the pair by mistake is
    rejected instead of being locked in the pair forever."""
    chain = Chain()
    pool, _ = new_pool(chain)
    pool.add_liquidity(1_000 * E18, 1_000 * E18)

    try:
        tx = pool.pair._fn("sync")().transact({"from": chain.deployer, "value": E18})
        accepted = chain.w3.eth.wait_for_transaction_receipt(tx).status == 1
    except Exception:
        accepted = False
    if accepted:
        print(f"    the pair now holds {chain.w3.eth.get_balance(pool.pair.address) / E18} ETH, "
              f"with no way to withdraw it")
    check(not accepted, "sending ETH with a call to the pair is rejected")


# ---------------------------------------------------------------------------- main

SECTIONS = [
    ("1. Neither compiler catches", [
        test_fee_minted_exactly,
        test_fee_off_and_on,
        test_burn_pays_against_supply_after_fee,
        test_transfer_from_spends_spender_allowance,
        test_random_sequence_invariants,
    ]),
    ("2. SCIF catches, Solidity doesn't", [
        test_scif_rejects_approve_for_another_owner,
        test_scif_rejects_transfer_from_without_allowance,
        test_scif_rejects_transfer_with_swapped_arguments,
        test_scif_rejects_public_mint,
        test_scif_rejects_initialize_without_factory_check,
        test_scif_rejects_set_fee_to_without_setter_check,
    ]),
    ("3. Solidity catches, SCIF doesn't", [
        test_lock_blocks_reentry,
        test_reserves_bounded_by_uint112,
        test_timestamp_wraps,
        test_rejects_eth,
    ]),
]


def main() -> None:
    names = sys.argv[1:]
    selected = []
    for title, tests in SECTIONS:
        chosen = [t for t in tests if not names or t.__name__ in names]
        if chosen:
            selected.append((title, chosen))
    failures, count = [], 0
    for title, tests in selected:
        print(f"\n===== {title}")
        for test in tests:
            count += 1
            run_one(test, failures)
    print(f"\n{count - len(failures)} passed, {len(failures)} failed"
          + (f": {', '.join(failures)}" if failures else ""))
    sys.exit(1 if failures else 0)


def run_one(test, failures: list[str]) -> None:
    print(f"\n{test.__name__}: {test.__doc__.splitlines()[0]}")
    try:
        test()
        print("  PASS")
    except Failed as e:
        print(f"  FAIL: {e}")
        failures.append(test.__name__)
    except Exception:
        traceback.print_exc()
        print("  ERROR")
        failures.append(test.__name__)


if __name__ == "__main__":
    main()
