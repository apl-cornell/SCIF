# `lock(this)` does not stop reentrancy

SCIF's `lock(this) { … }` should stop any untrusted call from re-entering the contract
while the block runs, like the `nonReentrant` / `lock` modifier in Solidity. Up to
commit `f8020ee`, the compiler emitted the lock, but the check that should enforce it
was always true. A contract that relied on `lock(this)` could be drained.

**Status:** fixed by a one-word change to line 663 of `src/compile/CompileEnv.java`
(see below). All 429 compiler tests pass with the fix.

```bash
uniswapv2/scripts/.venv/bin/python examples/lock-reentrancy/run.py --broken-lock  # the bug, as before the fix
uniswapv2/scripts/.venv/bin/python examples/lock-reentrancy/run.py --fixed-lock   # with the fix
uniswapv2/scripts/.venv/bin/python examples/lock-reentrancy/run.py                # as the installed compiler generates it
```

`--broken-lock` and `--fixed-lock` rewrite the generated check to either form, so
both can be shown with either compiler.

```
The vault holds 9 tokens for other users; the attacker deposits 1 and calls withdrawAll:
  before  vault holds    9, attacker holds    1
  after   vault holds    0, attacker holds   10
  re-entrant calls into withdrawAll that got in: 9
```

With `--fixed-lock` the attacker ends with its own 1 token and the vault keeps 9.

## The example

[`Vault.scif`](Vault.scif) holds one token for its users. `withdrawAll` pays out
before zeroing the balance, the classic reentrancy shape, and guards it with
`lock(this)`:

```
public void withdrawAll() {
    lock(this) {
        uint amount = balances[sender];
        IToken{this} t = IToken(token);
        t.transfer(sender, amount);       // pays out first...
        balances[sender] = 0;             // ...then zeroes the balance
    }
}
```

[`Attack.sol`](Attack.sol) has two contracts:

- `HookToken`: an **honest** token that notifies a contract recipient after a
  transfer, as ERC-777 and "transfer and call" tokens do.
- `Attacker`: deposits 1 token and calls `withdrawAll`. When the vault pays it, the
  token notifies the attacker, and the attacker calls `withdrawAll` again. The vault
  is still inside the first call, with the lock held and the balance not yet zeroed,
  so it pays again. This repeats until the vault is empty.

The vault trusts its token (`assume { token => this; }`) and the token behaves
correctly. The re-entrant calls come from the attacker, a principal the vault does
not trust, which is exactly what the lock exists to stop.

## Why the lock does nothing

[`Vault.generated.sol`](Vault.generated.sol) is the Solidity SCIF generates for
the vault, with comments that walk through the attack step by step.

`lock(this)` compiles correctly: `acquireLock` sets a flag and `releaseLock` clears
it. The check that should read the flag is in the wrapper SCIF generates for every
public method:

```solidity
function withdrawAll_150f…() public payable {
    address sender = msg.sender;
    assert((bypassLocks(address(this)) || trusts(address(this), sender)));   // the lock check
    assert(true);
    return withdrawAll();
}

function bypassLocks(address from) internal returns (bool) {
    if (m_lock) { return trusts(address(this), from); }   // locked: only principals `this` trusts may enter
    else        { return true; }
}

function trusts(address a, address b) internal returns (bool) {
    return a == b || b == address(this) || m_trusts[a][b];
}
```

While the vault is locked, `bypassLocks(address(this))` returns
`trusts(this, this)`, and `trusts(a, a)` is always true. So the assertion holds for
every caller, locked or not. The check asks whether `this` trusts **itself**; it
should ask whether `this` trusts **the caller**.

## Where it comes from, and the fix

**[`src/compile/CompileEnv.java`, line 663](../../src/compile/CompileEnv.java#L663)**
(as of commit `f8020ee`), in `checkIfUnlocked(l_1, l_2)`:

```java
639    private compile.ast.Expression checkIfUnlocked(IfLabel l_1, IfLabel l_2) {
 …
660            String addr_1 = …;   // l_1, the method's begin label: the caller (sender)
661            String addr_2 = …;   // l_2, the method's internal label: this
 …
663            return new BinaryExpression("||", ifUnlocked(addr_2), ifTrust(addr_2, addr_1));
664            // return "(" + ifLocked(addr_1) + " && !" + ifTrust(addr_2, addr_1) + ")";// + name;
```

Line 663 generates `bypassLocks(address(this)) || trusts(address(this), sender)`.
`ifUnlocked` (line 320) emits the `bypassLocks(…)` call, and the check is added to
every public wrapper at lines 523 and 600, as
`checkIfUnlocked(funcLabels.begin_pc, funcLabels.to_pc)`. The fix is one word on
line 663:

```java
return new BinaryExpression("||", ifUnlocked(addr_1), ifTrust(addr_2, addr_1));
```

The fix generates `bypassLocks(sender)`: "not locked, or the caller is trusted by
`this`". The commented-out older code on line 664,
`ifLocked(addr_1) && !ifTrust(addr_2, addr_1)`, also used `addr_1`. `--fixed-lock`
applies exactly this change to the generated Solidity, and the attack fails.

## When it matters

- **The type checker is not wrong; the runtime protection is missing.** SCIF does not
  let a method write trusted state after calling an *untrusted* contract, lock or
  no lock. The vault compiles with or without `lock(this)`, because it trusts its
  token. So the lock here is defense in depth, as in Uniswap V2: it is there for
  when a trusted contract hands control to someone untrusted. That is the case this
  bug leaves open.
- **`send` is not affected in practice.** SCIF accepts `send(sender, x)` followed by
  a state write only inside `lock(this)`, so there the type checker does rely on the
  lock. But `send` compiles to Solidity's `.send`, which forwards only 2300 gas,
  too little to re-enter.
- **Every SCIF contract is affected,** not just this one. The check is generated for
  every public method whose begin label differs from its internal label.
- **Uniswap V2 port:** `test_lock_blocks_reentry` in
  [`uniswapv2/scripts/tests.py`](../../uniswapv2/scripts/tests.py) is the same attack
  on the pair: a token hook re-enters `sync()` in the middle of a `swap`.

## A second, smaller issue

`acquireLock` does not check whether the lock is already held, and `releaseLock`
always clears it. If a call nests inside another under the same lock (still
possible after the fix, for callers `this` trusts), the inner release unlocks the
outer call early. The fix is to refuse a lock that is already held, or to count
nesting depth. This is not tested here.
