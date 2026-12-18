"""
Talk to the SCIF port of Uniswap V2 on a local test chain (anvil).

Build first:   python3 uniswapv2/scripts/build.py
Then, e.g.:    uniswapv2/scripts/.venv/bin/python -i uniswapv2/scripts/uniswap_v2.py

    chain = Chain()                              # starts a private anvil for this session
    tokA = chain.deploy("TestToken", 10**24)     # 1,000,000 tokens with 18 decimals
    tokB = chain.deploy("TestToken", 10**24)
    pool = Pool.create(chain, tokA, tokB)
    pool.add_liquidity(1000 * E18, 1000 * E18)
    pool.swap_exact_in(pool.token0, 10 * E18)
    print(pool.state())

Two SCIF details are handled here so the rest of the code can stay readable:

  * SCIF compiles every public method under a hashed name (e.g. transfer_923a...).
    ScifContract maps the normal name ("transfer") to the hashed one using the ABI.
  * The Pair has no public getters for its reserves yet, so Pool reads them
    straight from contract storage, using the storage layout solc reports.
"""

import atexit
import json
import os
import re
import shutil
import socket
import subprocess
import time
from dataclasses import dataclass
from pathlib import Path

from eth_utils import keccak
from web3 import Web3
from web3.exceptions import ContractLogicError

SCRIPTS = Path(__file__).resolve().parent
ARTIFACTS = SCRIPTS / "build" / "artifacts.json"

E18 = 10**18          # one whole token (18 decimals)
MINIMUM_LIQUIDITY = 1000


# --------------------------------------------------------------------------- chain

class Chain:
    """A connection to a local anvil node, plus the compiled artifacts."""

    def __init__(self, url: str | None = None):
        """With no url, start a private anvil on a free port (stopped when Python exits).
        Pass a url (e.g. "http://127.0.0.1:8545") to use a node you started yourself."""
        if not ARTIFACTS.exists():
            raise SystemExit(f"{ARTIFACTS} not found: run `python3 uniswapv2/scripts/build.py` first")
        self.artifacts = json.loads(ARTIFACTS.read_text())
        if url is None:
            port = _free_port()
            _start_anvil(port)
            url = f"http://127.0.0.1:{port}"
        self.url = url
        self.w3 = Web3(Web3.HTTPProvider(url))
        if not self.w3.is_connected():
            raise SystemExit(f"cannot reach a node at {url}")
        self.accounts = self.w3.eth.accounts        # anvil's funded, unlocked accounts
        self.deployer = self.accounts[0]

    def deploy(self, name: str, *args, sender=None) -> "ScifContract":
        art = self.artifacts[name]
        factory = self.w3.eth.contract(abi=art["abi"], bytecode=art["bin"])
        tx = factory.constructor(*args).transact({"from": sender or self.deployer})
        receipt = self.w3.eth.wait_for_transaction_receipt(tx)
        return self.at(name, receipt.contractAddress)

    def at(self, name: str, address: str) -> "ScifContract":
        return ScifContract(self, name, address)

    def advance_time(self, seconds: int) -> None:
        """Move the chain's clock forward (the price oracle only updates when time passes)."""
        self.w3.provider.make_request("evm_increaseTime", [seconds])
        self.w3.provider.make_request("evm_mine", [])


def _free_port() -> int:
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def _port_open(host: str, port: int) -> bool:
    with socket.socket() as s:
        s.settimeout(0.3)
        return s.connect_ex((host, port)) == 0


def _start_anvil(port: int) -> None:
    anvil = shutil.which("anvil") or os.path.expanduser("~/.foundry/bin/anvil")
    proc = subprocess.Popen([anvil, "--silent", "--port", str(port)])
    atexit.register(proc.terminate)
    for _ in range(50):
        if _port_open("127.0.0.1", port):
            return
        time.sleep(0.1)
    raise SystemExit("anvil did not start")


# ------------------------------------------------------------------------ contracts

_HASHED = re.compile(r"^(?P<plain>.+)_[0-9a-f]{64}$")


class ScifContract:
    """A deployed contract whose methods can be called by their SCIF (unhashed) names."""

    def __init__(self, chain: Chain, name: str, address: str):
        self.chain, self.name, self.address = chain, name, address
        art = chain.artifacts[name]
        self.layout = art.get("storageLayout", {})
        self.contract = chain.w3.eth.contract(address=address, abi=art["abi"])
        self.names = {}   # plain name -> name in the ABI
        for item in art["abi"]:
            if item.get("type") == "function":
                m = _HASHED.match(item["name"])
                self.names.setdefault(m["plain"] if m else item["name"], item["name"])

    def _fn(self, method: str):
        if method not in self.names:
            raise AttributeError(f"{self.name} has no public method {method!r}")
        return self.contract.functions[self.names[method]]

    def call(self, method: str, *args, sender=None):
        """Read-only call (no transaction)."""
        return self._fn(method)(*args).call({"from": sender or self.chain.deployer})

    def send(self, method: str, *args, sender=None):
        """Send a transaction; raises Reverted with the contract's message if it fails."""
        sender = sender or self.chain.deployer
        fn = self._fn(method)(*args)
        try:
            fn.call({"from": sender})            # dry run first, to get a readable revert reason
        except ContractLogicError as e:
            raise Reverted(f"{self.name}.{method} reverted: {e.message or e}") from None
        tx = fn.transact({"from": sender})
        receipt = self.chain.w3.eth.wait_for_transaction_receipt(tx)
        # The dry run can pass and the mined transaction still fail (e.g. when the
        # next block's timestamp differs), so check the outcome too.
        if receipt.status != 1:
            raise Reverted(f"{self.name}.{method} reverted when mined (tx {tx.hex()})")
        return receipt

    def storage(self, label: str) -> int:
        """Read a uint/address state variable directly from storage, by its name."""
        for var in self.layout.get("storage", []):
            if var["label"] == label:
                raw = self.chain.w3.eth.get_storage_at(self.address, int(var["slot"]))
                return int.from_bytes(raw, "big")
        raise KeyError(f"{self.name} has no state variable {label!r}")

    def __repr__(self):
        return f"<{self.name} at {self.address}>"


class Reverted(Exception):
    pass


# ----------------------------------------------------------------------------- pool

@dataclass
class PoolState:
    reserve0: int
    reserve1: int
    total_supply: int          # LP tokens in existence
    price0_cumulative: int
    price1_cumulative: int
    block_timestamp_last: int
    k_last: int

    @property
    def k(self) -> int:
        return self.reserve0 * self.reserve1

    @property
    def price0(self) -> float:
        """Price of token0 in token1 (reserve1 / reserve0)."""
        return self.reserve1 / self.reserve0 if self.reserve0 else float("nan")


class Pool:
    """A pair plus its two tokens, with the operations the Router would normally do."""

    def __init__(self, chain: Chain, pair: ScifContract, token0: ScifContract, token1: ScifContract):
        self.chain, self.pair, self.token0, self.token1 = chain, pair, token0, token1

    @classmethod
    def create(cls, chain: Chain, token_a: ScifContract, token_b: ScifContract, factory=None) -> "Pool":
        factory = factory or chain.deploy("UniswapV2Factory", chain.deployer)   # the deployer sets the fee
        receipt = factory.send("createPair", token_a.address, token_b.address)
        pair_address = factory.contract.events.PairCreated().process_receipt(receipt)[0]["args"]["pair"]
        pair = chain.at("UniswapV2Pair", pair_address)
        # The pair sorts its tokens by address; match that order here.
        t0, t1 = sorted([token_a, token_b], key=lambda t: int(t.address, 16))
        return cls(chain, pair, t0, t1)

    # --- reading

    def state(self) -> PoolState:
        p = self.pair
        return PoolState(
            reserve0=p.storage(_first(p, "reserve0", "_reserve0")),
            reserve1=p.storage(_first(p, "reserve1", "_reserve1")),
            total_supply=p.call("totalSupply"),
            price0_cumulative=p.storage(_first(p, "price0CumulativeLast", "_price0CumulativeLast")),
            price1_cumulative=p.storage(_first(p, "price1CumulativeLast", "_price1CumulativeLast")),
            block_timestamp_last=p.storage(_first(p, "blockTimestampLast", "_blockTimestampLast")),
            k_last=p.storage(_first(p, "kLast", "_kLast")),
        )

    def lp_balance(self, who=None) -> int:
        # The port's balanceOf{owner} only answers a caller that acts for `owner`,
        # so ask as `who` (a read-only call can claim any sender).
        who = who or self.chain.deployer
        return self.pair.call("balanceOf", who, sender=who)

    # --- operations (each one is what UniswapV2Router02 does for a user)

    def add_liquidity(self, amount0: int, amount1: int, sender=None) -> int:
        """Deposit both tokens and mint LP tokens to the sender. Returns LP tokens minted."""
        sender = sender or self.chain.deployer
        before = self.lp_balance(sender)
        self.token0.send("transfer", self.pair.address, amount0, sender=sender)
        self.token1.send("transfer", self.pair.address, amount1, sender=sender)
        self.pair.send("mint", sender, sender=sender)
        return self.lp_balance(sender) - before

    def remove_liquidity(self, lp_amount: int, sender=None) -> tuple[int, int]:
        """Return LP tokens and receive both tokens back. Returns (amount0, amount1)."""
        sender = sender or self.chain.deployer
        b0, b1 = self.token0.call("balanceOf", sender), self.token1.call("balanceOf", sender)
        self.pair.send("transfer", self.pair.address, lp_amount, sender=sender)
        self.pair.send("burn", sender, sender=sender)
        return (self.token0.call("balanceOf", sender) - b0, self.token1.call("balanceOf", sender) - b1)

    def quote_out(self, token_in: ScifContract, amount_in: int) -> int:
        """V2's getAmountOut: output for amount_in after the 0.3% fee."""
        s = self.state()
        r_in, r_out = (s.reserve0, s.reserve1) if token_in is self.token0 else (s.reserve1, s.reserve0)
        amount_in_with_fee = amount_in * 997
        return amount_in_with_fee * r_out // (r_in * 1000 + amount_in_with_fee)

    def swap_exact_in(self, token_in: ScifContract, amount_in: int, sender=None, amount_out=None) -> int:
        """Sell amount_in of token_in. Returns the amount of the other token received.

        Passing a larger amount_out than quote_out() allows is how you watch the
        pair's constant-product check (UniswapV2: K) reject a bad trade.
        """
        sender = sender or self.chain.deployer
        out = self.quote_out(token_in, amount_in) if amount_out is None else amount_out
        amount0_out, amount1_out = (0, out) if token_in is self.token0 else (out, 0)
        token_in.send("transfer", self.pair.address, amount_in, sender=sender)
        self.pair.send("swap", amount0_out, amount1_out, sender, b"", sender=sender)
        return out


def _first(contract: ScifContract, *labels: str) -> str:
    """The first of several possible state-variable names that the contract has."""
    present = {v["label"] for v in contract.layout.get("storage", [])}
    for label in labels:
        if label in present:
            return label
    raise KeyError(f"{contract.name} has none of {labels}")


def fmt(amount: int) -> str:
    """An 18-decimal amount as a readable number."""
    return f"{amount / E18:,.4f}"
