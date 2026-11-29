# Review-only live market data change

The phone connects to an authenticated Vercel NDJSON stream. The bridge uses Kalshi's authenticated WebSocket orderbook_delta channel (unconflated). No credentials or private account messages are forwarded. The existing real-money order path remains password-gated. No order is placed by these tests.

Behavior: a distinct exact 50-cent quote on either side starts a watch; a subsequent quote reaching/crossing 60 cents within 120 seconds and no higher than the existing entry ceiling is eligible. Do not infer a 50-cent touch from a jump across it. A dip below 50, invalid or stale data, market rollover, or a disconnect invalidates the watch. A 70+ quote is missed. Existing hours, eligible minutes, risk checks and 69-cent maximum fill remain unchanged. The stream is intentionally recycled before the Vercel duration limit; no anchor survives reconnection.

Limitations: live WebSocket handshake, Vercel NDJSON flushing, timing under real network load, and Kalshi demo order/receipt validation must be tested before production. A price signal is not a fill guarantee. API calls to verify market and cash may take seconds. Vercel stream durations and charges depend on project settings. Do not install a new signed APK or reset an uncertain prior order until order history has been reviewed.

Offline tests: node --test tools/test_vercel_bridge.js tools/test_kalshi_quote_stream.js; ./gradlew testDebugUnitTest. Review PR workflow runs these without live secrets.
