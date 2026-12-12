# Adaptive BTC live Start strategy (rule 93)

- Only the new BTC strategy is allowed by pattern_buy when both existing live flags are enabled. The Android client requires the matching server capability.
- Start asks for the session balance and password. Allocate 30% of the opening UTC-day session balance per trade; cap by remaining session money and actual exchange cash. No daily deposits.
- The phone keeps same-market signed book samples from six minutes left; the last three minutes may qualify. If original side midpoint is 69–71c and at least 10c lower than the observed midpoint 180–190 seconds earlier, buy the opposite side. The live book is a proxy for historical trade prints; this is not identical to the original backtest.
- Read-only websocket quote updates arrive as available; worker polls the queue at most 250ms and exits use best-effort 250ms REST pacing. Server rotates long streams before the 300s runtime limit. Missing or stale data skips entries. Price movement outside the observed entry ask ±2c is rejected. The IOC order sizes at the upper price limit plus a conservative fee reserve and may partially fill or not fill. No blind retry or promise of immediate execution.
- Exit on observed executable held-side bid >=60c or <=10c. Reduce-only IOC limits adverse movement to 2c per fresh quote; partial exits are reconciled and retried on a fresh bid. Stops are not guaranteed. Settlement is reconciled if no exit fills.
- The +5% realized daily net profit latch persists in the local ledger and pauses entries until midnight UTC, even after a Stop/Start with the same balance. Day rollover waits until flat. An explicit different budget before the daily target establishes a new baseline. Existing 50% exchange drawdown lock remains; session balance has its own 50% lock. Stop blocks new buys but lets known exposure finish under the existing exit/settlement policy.
- No live order or deployment is authorized by this commit. Review CI and run against a safe demo account before enabling real execution. Historical results are in-sample, subject to slippage, and not guaranteed.

## Authorization
The existing server password session lasts 24 hours. The app stops opening new positions at least 20 minutes before expiry and asks the user to reauthorize once flat. This is not unattended indefinite trading. Authentication is not weakened and the password is not stored. A process kill, session expiry, loss of network, illiquid book, or unresolved position can still prevent timely exits. 

## Live incident fixes (v2)
The original live midpoint range 69–71c produced more and worse trades than the exact-price historical proxy. Rule 93 now requires exactly 70c midpoint (not a trade-print equivalent), and still uses a 2c execution cushion on the opposite ask. This is not a validated live edge.
The 30% daily allocation is a ceiling; actual all-in order budget is limited to the remaining 10% of opening UTC-day balance at risk, and the remaining session 50% floor. This deliberately reduces initial allocation to at most 10%. A losing day or insufficient whole-contract risk budget blocks further entries; the daily baseline is not reset by editing the budget. A 5% daily profit target remains.
One zero-fill IOC may be retried using the same original price cap and fresh book/risk checks, within 4 seconds of the original signal. Partial fills and ambiguous writes are never retried. Quarter-boundary prefetch races are handled as normal misses. Normal stream rotation reconnects without failure backoff. No alternative profit target or trailing exit is enabled: historical proxy tests did not support them.

## v3: user-requested take profit
The live take-profit trigger is now an executable held-side bid of 60 cents or higher. The 10-cent stop and daily risk/profit rules are unchanged. This exit change has not been validated on independent live data.
