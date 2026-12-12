# BTC one-second Backtest data export

The existing Android Backtest button downloads the exact Kalshi CF Benchmarks BRTI USD index via the existing password-protected read-only history scope. It requests the most recent 100 completed UTC dates at launch, excluding the current incomplete day: 2,400 hourly requests before cache hits, 8,640,000 expected seconds, 100 daily CSVs. The server already accepts the previous 105 days, so this change requires no server or live-strategy changes.

Existing daily CSVs in the legacy cache directory are validated and reused. Incomplete days request only incomplete hours. Complete hourly checkpoints survive cancellation or process death; a failed or expired authorization can be resumed with Backtest and the password. If restarted on a later UTC date, the target rolling window moves and overlapping dates are reused. Download CSV Files exposes only the selected window. Completed files remain available if interrupted. Source gaps and conflicting observations stay marked MISSING; no interpolation or synthetic ticks.

This is an index-price data export, not a contract order-book backtest or a claim that all observations are available. The actual provider retention, permissions, rate limits, network availability, storage and session lifetime determine completeness. No real orders can be placed from this data path.
