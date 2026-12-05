# PatientTrader

Android overlay that reads the chart on screen, scores the market, waits for a confirmed
multi-strategy setup at the start of a candle, and taps the BUY / SELL circles you place
over your trading app's buttons.

## Build
Push this folder to a GitHub repo (keep `.github`). Actions > "Build APK" runs automatically;
download `PatientTrader-debug-apk` from the run's Artifacts.

## What it does
- **Screen reading (OCR, ML Kit, on-device):** market name, payout %, balance, server clock,
  candle countdown, timeframe, time axis, price axis, trade time. Candle timeframe is automatic.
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
- **Win counter / loss limit:** every win is counted (the bot never stops on wins). Reaching the Loss limit stops it. RESET clears W/L.
- **Trend ride:** when candles are clean and a long trend is developing (EMA stack + slope, higher-timeframe agreement, efficiency ratio, ADX rising, run of real candles, higher-lows/lower-highs, clean wicks, building momentum, price not stretched, RSI not exhausted, forming candle moving with the trend) it sneaks in with the trend, also later in the candle than normal setups.
- **Human gut (live candle):** the bot no longer waits for the next candle. Every setup is checked against the candle that is forming right now and fires at once if that candle agrees (not reversing, not rejecting, not already run too far, price velocity of the last 3 s agrees). With no classic setup it can still act on instinct: a strong live breakout with the trend, or a live stop-hunt rejection at an extreme. Each needs a conviction score above the mode threshold (SAFE 0.80 / BALANCED 0.70 / RISKY 0.60, raised after losses). Instinct entries switch off after 2 losses in a row.
- **Several trades per candle (with discipline):** up to 2 / 3 / 4 per candle (SAFE / BALANCED / RISKY). A second entry in the same candle is only allowed in the same direction after the first one WON. After a loss the bot sits out the rest of that candle and takes a 5 s breather. No flip-flopping, no revenge trades.
- **Trade sec:** type any seconds (e.g. 3); 0 = read from the screen. Used for the result check and cooldown.
- **HIDE:** collapses the inputs and info line so the panel is small.
- **MODE:** SAFE / BALANCED / RISKY (SAFE also refuses trades against the higher-timeframe trend).
- **Tapping:** taps are checked and retried; the last tap result shows in the info line.

## Use
1. Open app: allow overlay, enable accessibility service, Start overlay (accept screen capture).
2. Open the trading app, set amount and expiry there yourself.
3. Drag BUY circle onto Buy, SELL circle onto Sell.
4. Press START in DEMO first and watch the W/L tally. Only then consider LIVE.
5. LIVE will not start unless the accessibility service is ON.

## v3 additions
- **MKT circle (blue):** drag it onto the market button at the top (put it on the flag side so the market name stays readable). With **AUTO MKT: ON** the bot opens the market list, reads every row + payout by OCR, scrolls down the list when nothing suitable is visible, picks the best-paying market it has not rejected, then watches the new chart for a few seconds. Poor/risky charts are rejected (and remembered for 10 minutes) and the next market is tried. After 6 rejected markets it stops and tells you. With AUTO MKT OFF it behaves as before (stop + CHANGE MARKET).
- **Very risky market = change market:** spikes, flat candles or heavy chop for 8 s, poor candles, no setups, low payout or no candles all trigger a switch.
- **Gut always on, faster:** scan every 0.25 s, new "Gut push" instinct (fast one-way move, e.g. price dropping fast, with room to run). Instinct entries get pickier after losses and for long trade times (60 s+ needs higher-timeframe agreement); entries only happen while enough of the candle is left for the trade time.
- **COPY (optional, off by default):** polls a feed URL you paste in `Copy feed URL` (JSON, see `CopyFeed.kt`), accepts only providers with a verified win rate >= 72% and >= 150 trades, and still runs every signal through the live-chart, quality, payout and candle-discipline checks. No provider is bundled: you must supply a feed you trust.
- **Compact view:** HIDE (or tap the title line) leaves only the title line and the report log; the small red square stops the bot. Tap the title again to bring the menu back. BUY/SELL circles shrink while hidden.

## v3.1
- **Any zoom:** needs only 22 candles on screen (was 30, so a zoomed-in chart showing 28 was stuck on "Learning chart 28/30"). ADX shortens its period automatically on short charts, and the flat/size filters no longer assume one zoom level.
- **COPY:** shows `COPY: NO PROVIDER` and cannot be switched on until a professional provider (verified win rate >= 72%, >= 150 trades) is available from a source in `CopyFeed.BUILTIN_SOURCES` (empty: no verifiable provider exists yet) or the optional feed URL box. When one appears the button turns green and can be switched on.
