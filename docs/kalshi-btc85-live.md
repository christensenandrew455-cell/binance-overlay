# BTC 85-cent settlement live policy

- BTC 15-minute markets only; 24-hour monitoring; exact executable YES or NO ask of 85 cents in the final four minutes. No momentum filter. Server rechecks signed quote and fresh order book before IOC. No price cushion above 85 cents.
- Hold to settlement, no per-position stop or take profit. One position account-wide and one order attempt per market; never retry unknown writes. STOP blocks new orders, retains monitoring until settlement.
- Allocate 7% of current selected session balance, including fee reserve, whole contracts, maximum 100. Account cash and server risk checks additionally constrain quantity.
- Stop new entries for the Eastern calendar day at confirmed net loss of 10% or net profit of 25% of opening selected balance. No same-day reset on stop/start. Existing 50% account/session safety lock remains.
- Password first, then full verified spendable funds or a smaller custom amount. Password is not persisted. Daily stats use Eastern dates.
- Calculated 100-day contract probabilities were simulated, not actual executable quotes. Saved signals include two sides in some markets. This implementation deliberately uses actual executable quotes and one position, not synthetic fills; live profitability is unverified. Authorization expiration and API downtime can interrupt trading. No automatic start after process restart.
- Dashboard no longer exposes backtest, merge/export, or price trace downloads. Research source remains in repository. The audit database retains events; screen shows latest 120, copy shows latest 5000. Existing unresolved-order recovery remains visible when relevant.
