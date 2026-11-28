# Kalshi Trader — temporary two-variable live setup

Vercel Production variables required by the trading bridge:

- `KALSHI_API_ID`: Kalshi API Key ID
- `KALSHI_API_KEY`: Kalshi private signing key

No `BINANCE_API_KEY`, `KALSHI_OWNER_ACCESS_CODE`, or Android signing
credentials are required by the trading code. Binance public price endpoints
do not require a private API key. The private Kalshi key must stay in Vercel
and must never be committed to GitHub or embedded in the APK.

## Phone usage

The app retains Android fingerprint unlock. START no longer asks for a
password; it checks the real Kalshi balance and then starts the foreground
trading loop, which can submit REAL orders. REFRESH checks the balance.
STOP halts future orders; it does not cancel already filled orders.
COPY LOGS copies the local diagnostic log.

Market: Kalshi KXBTC15M. Hours (America/New_York): 10:00–13:00 and
17:00–19:00. Eligible minutes remaining: 12, 10, 9, 8, 7 and 5.
An entry requires best ask to rise from <=50 cents to exactly 60 cents
within two minutes. The bankroll/risk controls remain unchanged, including
30% sizing capped at $600, the $100 minimum equity and loss controls.

**Security warning:** This temporary passwordless Vercel server exposes a
public order API. Fingerprint protects the phone screen, NOT the remote
endpoint. Anyone able to reach that endpoint could potentially place live
trades against the Kalshi balance. Do not leave this configuration exposed
with funds you cannot afford to lose. Restore server-side authentication
before relying on live operation.

Every push to main produces a new locally signed APK release on GitHub.
Each new build uses a different certificate: uninstall the previous app
before installing the new one. Uninstalling removes local data. A successful
APK build is not proof of live Kalshi connectivity, fills or settlement.
The currently hardcoded Vercel URL in the APK must be changed when moving
to a different Vercel project. A new Vercel deployment is required to activate
server changes.
