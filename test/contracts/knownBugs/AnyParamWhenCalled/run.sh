#!/bin/bash
# Known bug: an {any}-labeled parameter of a public method is rejected once
# another contract imports and calls that contract.
#
# Run from anywhere:  test/contracts/knownBugs/AnyParamWhenCalled/run.sh
#
#   1. Token.scif alone                          -> compiles
#   2. Wallet.scif (imports and calls Token)     -> FAILS, inside Token.scif
#   3. WalletWorkaround.scif (TokenWorkaround)   -> compiles
#
# Expected: all three compile. Actual: step 2 fails.

HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../../../.." && pwd)"
OUT="$(mktemp -d)"

step() {
    local label="$1" file="$2"
    echo "=== $label: $(basename "$file")"
    local log="$OUT/$(basename "$file" .scif).log"
    (cd "$REPO" && ./scif -c "$file" -o "$OUT/$(basename "$file" .scif).sol") > "$log" 2>&1
    if [ -s "$OUT/$(basename "$file" .scif).sol" ]; then
        echo "    compiles"
    else
        echo "    FAILS:"
        grep -E '^[0-9]+\.|Constraint violated' "$log" | sed 's/^/    /'
    fi
    echo
}

step "1. callee alone"              "$HERE/Token.scif"
step "2. caller that imports it"    "$HERE/Wallet.scif"
step "3. caller, with workaround"   "$HERE/WalletWorkaround.scif"
echo "(generated Solidity and logs in $OUT)"
