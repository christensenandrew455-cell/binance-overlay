# BTC YES/NO six-minute strategy
Exploratory candidate, no independent validation. Live uses signed executable asks rather than historical trade prints, so results may differ.
- BTC YES or NO, exactly six minutes remaining (up to 2s observation delay), 55–74c ask on the selected side, 08:00–20:00 Eastern entry time. 1c adverse cushion, absolute 75c limit.
- No take profit. 54c stop below actual fill; 43c trailing stop after +4c observed gain; otherwise official settlement.
- 30% of the opening Eastern calendar day's session balance, fixed all day; confirmed net P/L rolls into next day's stake. $80 yields $24 initial target including fee reserve. Explicit manual balance edit resets daily stake.
- Existing real-account 50% starting-equity lock, cash availability, one position, durable claims, IOC, and 1000-contract ceiling remain. Stops do not guarantee fills. Review unresolved positions after restart.
- Deployment gate: KALSHI_DAILY_BTC_ENABLED=true switches server strategy. Unset preserves old server; the new Android app refuses to start with the old server version. This branch does not enable live orders or deploy production. Review offline checks and forward paper evaluation first.

- Order session lifetime is 24 hours, covering a full daily trading window; reauthorize before expiration. No password persistence or automatic token rotation.
