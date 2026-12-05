# PatientTrader

Android overlay that reads the chart on screen, scores the market, waits for a confirmed
multi-strategy setup at the start of a candle, and taps the BUY / SELL circles you place
over your trading app's buttons.

## Build
Push this folder to a GitHub repo (keep `.github`). Actions > "Build APK" runs automatically;
download `PatientTrader-debug-apk` from the run's Artifacts.

## What it does
- **Screen reading (OCR, ML Kit, on-device):** market name, payout %, balance, server clock,
  candle countdown, timeframe, time axis, price axis, trade time. Timeframe and trade time are
  always automatic (no inputs).
- **18 strategies voting together:** pullback, EMA cross, MACD, RSI reversal, Bollinger bounce,
  Bollinger squeeze, Stochastic, engulfing, pin bar, support/resistance, Donchian breakout,
  Heikin-Ashi, 3-candle momentum, **Supertrend, liquidity sweep, morning/evening star,
  inside-bar breakout, RSI divergence**.
- **Smarter voting:** weights change with the regime (TREND / RANGE / MIX), with a higher-timeframe
  trend read from 4x candles, and with a per-strategy win/loss memory (strategies that keep winning
  count more, losers count less). After a loss the bar rises a little, after a win it relaxes.
  It will not chase an already-huge candle.
- **Market quality score (0-100):** bad charts block trading.
- **CHANGE MARKET:** if candles stay poor, no setup shows for 150 s, payout drops under 80% or no
  candles are found, the bot stops, vibrates and tells you to change the market yourself.
- **Limits:** Win target and Loss limit (counts). Reaching either stops the bot. RESET clears W/L.
- **MODE:** SAFE / BALANCED / RISKY (SAFE also refuses trades against the higher-timeframe trend).
- **Tapping:** taps are checked and retried; the last tap result shows in the info line.

## Use
1. Open app: allow overlay, enable accessibility service, Start overlay (accept screen capture).
2. Open the trading app, set amount and expiry there yourself.
3. Drag BUY circle onto Buy, SELL circle onto Sell.
4. Press START in DEMO first and watch the W/L tally. Only then consider LIVE.
5. LIVE will not start unless the accessibility service is ON.
