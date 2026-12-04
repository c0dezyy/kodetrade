# PatientTrader

Android overlay that reads the chart on screen, waits for a stable setup, and taps the
BUY / SELL circles you place over Pocket Option's buttons.

## Build
Push this folder to a GitHub repo (keep the `.github` folder). Actions > "Build APK" runs
automatically; download `PatientTrader-debug-apk` from the run's Artifacts and install it.

## Use
1. Open app: allow overlay, enable accessibility service, Start overlay (accept screen capture).
2. Open Pocket Option, set amount and expiry there yourself.
3. Drag BUY circle onto Buy, SELL circle onto Sell.
4. START in DEMO mode first and watch the signals. Tap DEMO to switch to LIVE.
