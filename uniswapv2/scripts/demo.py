#!/usr/bin/env python3
"""
Demo: run the SCIF port of Uniswap V2 core on a local chain, check its key
guarantees, and plot what happened.

    python3 uniswapv2/scripts/build.py              # compile SCIF -> Solidity -> bytecode
    uniswapv2/scripts/.venv/bin/python uniswapv2/scripts/demo.py [--show]

Scenario:
  1. Deploy two test tokens and a pair.
  2. Alice adds liquidity (1,000 A + 1,000 B).
  3. Bob makes a series of swaps in both directions; time passes between them,
     so the on-chain price oracle accumulates.
  4. An over-greedy swap is attempted and must be rejected by the pair's
     constant-product check ("UniswapV2: K").
  5. Alice removes her liquidity and ends up with more than she put in
     (the 0.3% trading fees).

Checks (the script stops with an error if any fails):
  * k = reserve0 * reserve1 never decreases across a swap (fees only add to it);
  * the greedy swap reverts;
  * the pool's reserves always equal its actual token balances after each step.

Plots are written to uniswapv2/scripts/plots/ (pass --show to also open them).
"""

import sys
from pathlib import Path

import matplotlib
if "--show" not in sys.argv:
    matplotlib.use("Agg")          # write files only, no window
import matplotlib.pyplot as plt

from uniswap_v2 import E18, Chain, Pool, Reverted, fmt

PLOTS = Path(__file__).resolve().parent / "plots"


def check(condition: bool, message: str) -> None:
    if not condition:
        raise SystemExit(f"CHECK FAILED: {message}")
    print(f"  ok: {message}")


def main() -> None:
    chain = Chain()
    alice, bob = chain.accounts[0], chain.accounts[1]

    print("Deploying tokens and pair")
    token_a = chain.deploy("TestToken", 1_000_000 * E18, sender=alice)
    token_b = chain.deploy("TestToken", 1_000_000 * E18, sender=alice)
    pool = Pool.create(chain, token_a, token_b)
    print(f"  pair   {pool.pair.address}")
    print(f"  token0 {pool.token0.address}\n  token1 {pool.token1.address}")

    # Give Bob some of each token to trade with.
    for t in (pool.token0, pool.token1):
        t.send("transfer", bob, 500 * E18, sender=alice)

    history = []   # (label, PoolState)

    def snapshot(label: str):
        s = pool.state()
        history.append((label, s))
        b0 = pool.token0.call("balanceOf", pool.pair.address)
        b1 = pool.token1.call("balanceOf", pool.pair.address)
        check(s.reserve0 == b0 and s.reserve1 == b1, f"reserves match balances after {label}")
        return s

    print("\nAlice adds liquidity: 1,000 + 1,000")
    minted = pool.add_liquidity(1_000 * E18, 1_000 * E18, sender=alice)
    print(f"  LP tokens minted to Alice: {fmt(minted)} (1,000 units locked forever as MINIMUM_LIQUIDITY)")
    snapshot("add liquidity")

    print("\nBob swaps")
    trades = [(pool.token0, 50), (pool.token0, 100), (pool.token1, 80),
              (pool.token1, 200), (pool.token0, 30), (pool.token1, 25)]
    for i, (token_in, amount) in enumerate(trades, 1):
        chain.advance_time(60)                       # a minute passes between trades
        before = pool.state()
        side = "token0 -> token1" if token_in is pool.token0 else "token1 -> token0"
        out = pool.swap_exact_in(token_in, amount * E18, sender=bob)
        after = snapshot(f"swap {i}")
        print(f"  swap {i}: {amount} {side}, received {fmt(out)}; price0 now {after.price0:.4f}")
        check(after.k >= before.k, f"k did not decrease in swap {i}")

    print("\nBob tries to take more than the curve allows")
    honest = pool.quote_out(pool.token0, 10 * E18)
    try:
        pool.swap_exact_in(pool.token0, 10 * E18, sender=bob, amount_out=honest + honest // 10)
        check(False, "greedy swap was rejected")
    except Reverted as e:
        print(f"  {e}")
        check("K" in str(e), "greedy swap was rejected by the constant-product check")

    print("\nAlice removes all her liquidity")
    lp = pool.lp_balance(alice)
    got0, got1 = pool.remove_liquidity(lp, sender=alice)
    print(f"  received {fmt(got0)} token0 + {fmt(got1)} token1 for {fmt(lp)} LP tokens")
    final = history[-1][1]                            # pool state just before removal
    snapshot("remove liquidity")
    check(got0 > 0 and got1 > 0, "Alice got both tokens back")
    # Compare with simply holding the 1,000 + 1,000 she deposited, both valued in
    # token0 at the final pool price. The difference is fees earned minus
    # "impermanent loss" (the cost of the pool rebalancing as the price moved).
    to_token0 = lambda a0, a1: a0 + a1 * final.reserve0 // final.reserve1
    from_pool = to_token0(got0, got1)
    if_held = to_token0(1_000 * E18, 1_000 * E18)
    print(f"  worth {fmt(from_pool)} token0 at the final price; holding instead would be worth "
          f"{fmt(if_held)} ({(from_pool - if_held) / if_held:+.3%}: fees minus impermanent loss)")

    oracle = pool.state()
    print(f"\nPrice oracle: price0CumulativeLast = {oracle.price0_cumulative}")
    check(oracle.price0_cumulative > 0, "price oracle accumulated over time")

    plot(history)
    print(f"\nAll checks passed. Plots in {PLOTS}")
    if "--show" in sys.argv:
        plt.show()


def plot(history) -> None:
    PLOTS.mkdir(exist_ok=True)
    # Plot the trading phase only: after Alice withdraws, the pool is almost empty
    # (just MINIMUM_LIQUIDITY), which would squash every other point.
    trading = [(label, s) for label, s in history if label != "remove liquidity"]
    names = [label for label, _ in trading]
    states = [s for _, s in trading]
    x = [s.reserve0 / E18 for s in states]
    y = [s.reserve1 / E18 for s in states]

    # 1. The constant-product curve: every swap moves the pool along x·y = k.
    fig, ax = plt.subplots(figsize=(7, 6))
    k0 = states[0].k / E18**2
    lo, hi = min(x) * 0.85, max(x) * 1.15
    xs = [lo + (hi - lo) * i / 400 for i in range(401)]
    ax.plot(xs, [k0 / v for v in xs], "--", color="gray", label="x·y = k (after the deposit)")
    ax.plot(x, y, "-", color="lightsteelblue", zorder=2)                 # path taken
    ax.scatter(x, y, c=range(len(states)), cmap="viridis", zorder=3)
    for i, (xi, yi) in enumerate(zip(x, y)):
        ax.annotate(str(i), (xi, yi), textcoords="offset points", xytext=(5, 5), fontsize=9)
    ax.set_xlabel("reserve of token0")
    ax.set_ylabel("reserve of token1")
    ax.set_title("Pool state after each step, on the constant-product curve")
    legend = "\n".join(f"{i}: {n}" for i, n in enumerate(names))
    ax.text(0.98, 0.98, legend, transform=ax.transAxes, ha="right", va="top", fontsize=8,
            bbox=dict(boxstyle="round", facecolor="white", alpha=0.8))
    ax.legend(loc="lower left")
    fig.tight_layout()
    fig.savefig(PLOTS / "curve.png", dpi=130)

    # 2. Reserves, price, and growth of k over the sequence of swaps.
    fig, axes = plt.subplots(3, 1, figsize=(8, 8), sharex=True)
    idx = list(range(len(states)))
    axes[0].plot(idx, x, marker="o", label="reserve0")
    axes[0].plot(idx, y, marker="o", label="reserve1")
    axes[0].set_ylabel("reserves")
    axes[0].legend()
    axes[1].plot(idx, [s.price0 for s in states], marker="o", color="tab:green")
    axes[1].set_ylabel("price of token0\n(in token1)")
    growth = [(s.k / states[0].k - 1) * 100 for s in states]
    axes[2].plot(idx, growth, marker="o", color="tab:red")
    axes[2].set_ylabel("growth of k (%)")
    axes[2].set_xticks(idx)
    axes[2].set_xticklabels(names, rotation=30, ha="right", fontsize=8)
    axes[0].set_title("Pool over time: k only grows, because the 0.3% swap fee stays in the pool")
    fig.tight_layout()
    fig.savefig(PLOTS / "timeline.png", dpi=130)


if __name__ == "__main__":
    main()
