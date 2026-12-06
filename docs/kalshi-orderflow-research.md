# BTC final-minute order-flow experiment
This is a **separate local Node.js 22+ research runner**, not the Android live trading worker.
It never creates orders, uses funds, or changes the existing trading configuration.
Stop the old bot separately if you do not want that bot trading during the experiment.

## Run
Install the repository dependencies with `npm install`.
Provide `KALSHI_API_KEY_ID` (or `KALSHI_API_ID`) and `KALSHI_KEY_FILE` pointing to your private PEM locally.
Alternatively use a locally supplied PEM in `KALSHI_API_KEY`. Never commit credentials.
Run `node tools/kalshi-orderflow-research.js --self-test` for offline checks.
Run `node tools/kalshi-orderflow-research.js` for up to 24 hours.
Open http://127.0.0.1:8765 on the same machine. Ctrl+C stops collection.
The process must remain running. It is not a Vercel serverless task.
`ORDERFLOW_HOURS` (0–24), `ORDERFLOW_OUTPUT`, and `ORDERFLOW_PORT` configure duration, filename prefix, and loopback dashboard.
Default exchange feed is Binance.US BTCUSD public data; no Binance private key is used.
If you have a permitted alternative Binance public market-data endpoint, set `BINANCE_PUBLIC_WS` and `BINANCE_SYMBOL`.
Do not use this to bypass regional restrictions.

## Recorded data
NDJSON logs contain exchange frames and receipt times, raw Binance aggregate trades and top-20 snapshots, Kalshi order book/ticker/trades, official BRTI 5Hz ticks and final-minute averages, feature snapshots, rejected decisions, paper signals, and official settlement when available.
JSON reports contain the primary configuration and 576 independent hypothetical variants.
Keep the log files private; check disk space before starting.
The process does not recover outstanding paper signals after restart; unresolved settlements are explicitly listed.

## Initial heuristic
One hypothetical contract per variant per market, either side, final minute but at least five seconds before close. Require 10–30 cent ask, no more than three cent spread, at least one displayed contract, fresh feeds, complete settlement sample count, and warm history.
Primary: three-second directional share >=75%, relative volume >=3x, overlapping opposing liquidity depletion >=30%, distance to required remaining average <= historical 75th percentile absolute move at corresponding horizon.
Variants cross four volume windows, four directional shares, four surge thresholds, three depletion thresholds, three distance multipliers.
Estimated taker fees; displayed asks are not guaranteed fills. No live orders, no account-wide budget simulation, no guaranteed win rate.
Settlement threshold uses the exchange's count of observed final-minute one-second samples; fast 5Hz ticks are separate and never substituted for official averaging samples.
Binance top-20 depth is partial, order-book depletion can reflect fills or cancellations, the index is multi-exchange, and feed delay may affect signals. The absolute displacement measure is a heuristic, not a forecast of the remaining average. Do not infer a tradable edge from selecting the best of 576 variants on one day.
Live integration requires a validated capture, independently tested execution, budget enforcement, idempotency and reconciliation before the existing order gateway is changed.
