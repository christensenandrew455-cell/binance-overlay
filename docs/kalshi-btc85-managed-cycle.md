# BTC 85c managed cycle
- Original 85c ask, last 240 seconds, immediate server IOC capped at 85c.
- Once at 45 seconds remaining: sell if held executable bid is <=50c and positive. First fresh observation within one second; a missing checkpoint is logged, not substituted with a different time. One reduce-only IOC with a 1c adverse limit.
- After a fully confirmed sale only, one opposite-side 80c ask signal, IOC capped at 80c. No stop or TP on the second purchase. Unfilled/partial/uncertain exits do not authorize reentry.
- Reentry count is bounded by initial actual fill, conservative remaining 7% stake and pre-funded shard cash. Reserve up to twice the initial stake internally on the relevant shard before arming; original order remains the existing 7%.
- Stable order IDs and read-only reconciliation of complete exchange order/fill history and actual settlement revenue, after a 60-second post-close history visibility wait. Apply aggregate fees and net P&L once per market. Do not retry unknown writes.
- New APK opts in and checks server capability; older APKs keep original settlement-only behavior. Stop or disconnect disarms further server submissions; any in-flight order or remaining position still requires exchange reconciliation. No guarantee of fills or continuous service during process death.
- 100-contract cap, daily -10%/+25% limits and midnight ET reset preserved. Backtest prices were modeled, not live executable prices.
