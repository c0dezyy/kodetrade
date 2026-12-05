# PatientTrader

Android overlay that reads the chart on screen, scores the market, waits for a confirmed
multi-strategy setup at the start of a candle, and taps the BUY / SELL circles you place
over your trading app's buttons.

## Build
Push this folder to a GitHub repo (keep `.github`). Actions > "Build APK" runs automatically;
download `PatientTrader-debug-apk` from the run's Artifacts.

## What it does
- **Screen reading (OCR, ML Kit, on-device):** market name, payout %, balance, server clock,
  candle countdown, timeframe label (S15 / M1), time axis, price axis, trade time.
- **Candle clock:** timeframe is auto-detected (label > axis spacing > your setting) and the
  candle open is synced to the on-screen server clock or countdown. Entries only happen in
  the first seconds of a new candle.
- **13 strategies voting together:** pullback, EMA cross, MACD, RSI reversal, Bollinger bounce,
  Bollinger squeeze breakout, Stochastic, engulfing, pin bar, support/resistance rejection,
  Donchian breakout, Heikin-Ashi, 3-candle momentum. Weights change with the regime
  (ADX + efficiency ratio: TREND / RANGE / MIX).
- **Market quality score (0-100):** size, spikes, chop, wicks, trendiness, consistency.
  Bad charts block trading.
- **MKT: AUTO:** if candles stay poor, no setup appears for 150 s, or payout drops under 80%,
  it opens the market list, tries a high-payout market, scores its chart, keeps it if good.
- **Risk stops:** max trades, stop-loss % (needs balance readable), stop after 3 losses in a row.
- **MODE:** SAFE / BALANCED / ACTIVE strictness.

## Use
1. Open app: allow overlay, enable accessibility service, Start overlay (accept screen capture).
2. Open the trading app, set amount and expiry there yourself.
3. Drag BUY circle onto Buy, SELL circle onto Sell.
4. Leave Candle TF and Trade sec at 0 (auto). Press START in DEMO (signals only, scored on paper).
5. Only after you have watched the W/L tally for a while, consider LIVE.
