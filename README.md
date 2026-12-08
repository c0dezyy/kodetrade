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

## v3.3 (screen sync, TIME circle, ZOOM circle)
- **Timeframe misread fixed:** the trade-time picker's S3 / S15 / M1 / M3 buttons were being read as the chart timeframe (e.g. M3 = 180 s). Buttons are now recognised as a picker (needs the `00 : 00 : 03` spinner above them) and the chart timeframe is taken only from the label sitting right above the candle countdown.
- **Picker / market list detection:** if the trade-time picker or the market list covers the chart the bot does not trade; with LIVE + accessibility it closes the picker by itself.
- **Sync you can see:** every log line starts with `⏱11/30s✓` = seconds into the candle / timeframe, and the mark is `✓` when the server clock and the candle countdown agree within 1.5 s, `~` when only one is readable, `?` when unsynced. The info line shows `clk 17:30:11 cd19s Δ+0.1s`. Taps are stamped `TAP BUY 17:30:12 @12s/30s`.
- **Sync safety:** one misread digit cannot move the candle clock (a big jump has to repeat, or clock + countdown must agree). The old `source` text that grew with every OCR read is fixed. Frames older than 4 s stop decisions.
- **Faster, still safe:** loop runs every 150 ms (was 250 ms), OCR every 2 s. Confirmation is now measured in time (gut 350 ms, classic 450 ms, SAFE +150 ms, RISKY -150 ms, at least 2 reads) so a faster loop is not a less careful one.
- **TIME circle (purple):** drag it onto the **clock icon at the right end of the Time box** (not over the digits, so the value stays readable). With **AUTO TIME: ON** (LIVE only) the bot taps it, reads the S3/S15/S30/M1/... buttons from the screen, taps the right one, checks the box and closes the picker. Choice per decision: instinct (gut) = half a candle, classic setup = one candle, trend ride = 1.5 candles, never below S15 or above M5. The usual time is pre-set between candles so entries do not wait. Typing a number in *Trade sec* forces that time (snapped to the nearest button). If it fails twice the bot falls back to the time shown in the app for 5 min and says so.
- **ZOOM circle (orange):** drag it to the middle of the chart. **AUTO ZOOM: ON** pinches around it with two fingers until 28-80 candles are visible (fewer = pinch together/zoom out, more or very thin candles = spread/zoom in). If a pinch moves the chart the wrong way the direction is flipped automatically. ZOOM OUT / ZOOM IN buttons test it by hand. Needs the accessibility service.
- **Chart area:** the bottom of the candle area now stops above the order panel (found from the trade-time value), so the Time / Amount boxes and buttons are never read as candles. Our own circles are masked from candle pixels.
- **SET TIME button:** test the TIME circle by hand (bot stopped).

## v3.4 (counter fix, market hunting, sneak, 3-second mode)
- **Win/loss counter fixed.** Before, a LIVE trade was judged only by the balance read from the screen; when the balance was hidden (under the panel) or had not changed yet the result was "?" and nothing was counted. Now: the balance is used when it changed, otherwise the chart decides (entry price vs the price at the exact moment the trade ended, recorded for every trade). The log says `bal` / `chart` / `paper`, and the last result stays in the title line (`W3 L2 · LOSS BUY`). Result is judged 2.2 s after expiry.
- **Market going back and forth = leave.** Detector: candles flip colour almost every bar, no direction (efficiency ratio), or price just turned around. No entries while it shows, and the market is changed after 5 s (2.5 s once you have lost on it). Poor candles now trigger after 8 s (was 15), very risky after 5 s (was 8), no setup after 60 s (was 150).
- **Lost on this market? Change it.** 2 losses (more than wins) on one market, or 1 loss while it looks choppy = switch right away. Per-market W/L resets on every new market.
- **It keeps hunting.** New markets must also pass the chop check; 3 s of clean candles is enough to accept. After 14 rejected markets it forgets the rejects and goes around again (stops only after 3 rounds).
- **Sneak entry (new):** when the last 3 closed candles run one way with real bodies and clean wicks, trend (EMA, efficiency ratio, higher timeframe) agrees, RSI/stretch are not exhausted, and the forming candle plus the price speed of the last 1.5 s agree, it enters at once. Trade time for it = 0.75 candle.
- **Trade sec 1-5 (e.g. 3) = ULTRA FAST mode.** Loop every 50 ms. Decides only from the live push: price speed over ~1 s must be strong enough (stricter after losses) but not a spike, must not be stalling in the last 0.35 s, the forming candle must agree, no big opposite candle just before, at least 2 of the last 3 candles leaning the same way, not exhausted, market not choppy. Confirms in 150 ms and trades up to 250 ms into a candle. TIME circle sets S3.

## v3.6 - market awareness
- Never trades at first sight of a market: after START or a market change it watches candles + price speed for ~10 s.
- New scan (MarketScan.kt): detects many short candles and slow/dead markets; no entries and the market is changed after ~4 s (2 s after a loss).
- Market hunting never gives up: it scrolls the list both ways, rejects bad markets, and restarts the whole scan cycle (rejected markets are retried after 4 min).
- A new market is accepted only if >=70% of the observed samples were clean and short candles stayed under 50%.
- Candle reader: splits touching candles and retries with looser colours when few candles are found.

## v3.7 - sharper detection, speed, structure strategies, market potential
- **Candle detection (CandleReader.kt):** three reads per frame (strict colours, loose colours, and a palette learned from the chart's own green/red) and the best one is kept, scored by candle count x spacing regularity. Full-height lines (crosshair / grid) are no longer taken for candles. A 0..1 read confidence is kept in `CandleReader.confidence`.
- **Candle patterns (Patterns.kt):** hammer, shooting star, tweezer, piercing line, dark cloud, harami, exhaustion, three soldiers / crows, rising / falling three methods, bull / bear flag, marubozu. Reversal patterns count only after a leg and at a location (swing level, Bollinger band, RSI extreme); continuation patterns need the trend and higher timeframe to agree.
- **Structure strategies (Structure.kt):** break of structure, change of character, fair value gap retest, order block retest, squeeze release. Now 25 strategies vote.
- **Confluence:** when indicator votes, pattern votes and structure votes agree on one side, the weight is raised (+4% for two families, +12% for three).
- **Speed detection (Speed.kt):** price speed over 0.4 s / 1.2 s / 3 s in ATR per second, acceleration, and candle pace (forming candle range projected to the candle end). States SURGE / STEADY / STALL / TURN / DEAD. Entries are blocked when speed is turning or running against the trade, or spiking; a surge adds conviction, a stalling push removes it. Shown in the log as `spd STATE x.xxATR/s paceN`.
- **Market potential (Potential.kt):** long candles and runs of long candles in one direction (several sequences = the market trends in bursts) mark a market as having potential. Such a market is no longer rejected as "many short candles" / "slow", is accepted with a lower clean-share bar, gets 3x longer before "no setups" triggers a change, and a rejected market with potential is retried after 1 min instead of 4 and preferred in the list. A spike cancels potential.
- **Seq ride (new entry):** 2+ solid candles running one way in a market with potential, clean wicks, not exhausted or stretched, live candle and speed agree.
- **Memory between sessions:** what each strategy learned is saved and loaded at 70% weight, so recent results count more than older ones. RESET clears it.

## v3.8 - no decisions on a flipping candle, proper entries on strong candles
- **Forming-candle guard (Forming.kt), applied to every entry path:** no decision while the candle is still settling after its open, none while it keeps crossing its own open (unless it has been calm for a while and is now clearly moving one way), none on a big-range / tiny-body candle, and the live candle must already be moving WITH the trade. Counters restart every candle and when the chart shows a different candle than the one tracked.
- **Strong / long candle entry (`Gut long`):** while a candle is being made with a long one-way body (big move, high body share, clean against-wick, little give-back, price speed SURGE or STEADY, room to the next level, not chasing an exhausted run), it can enter at any point in the candle, not only at the open.
- **All limits depend on the mode:**

| | SAFE | BALANCED | RISKY |
|---|---|---|---|
| Settle after open | 15% of candle (min 3 s) | 10% (min 2 s) | 6% (min 1.2 s) |
| Flips of the open allowed | 1 | 2 | 3 |
| Calm time after a flip | 2.5 s | 1.8 s | 1.2 s |
| Min move with the trade | 0.22 ATR | 0.14 | 0.07 |
| Long candle size | 1.1 - 1.9 ATR | 0.9 - 2.2 | 0.7 - 2.6 |
| Max give-back | 18% | 25% | 33% |
| Against higher timeframe | never, trend must agree | no | allowed |

## v3.9 - win / loss counter fix
- BUY and SELL are judged by exactly the same rule: a win counts W, a loss counts L, whichever button was pressed.
- A lower balance right after a trade is no longer read as a loss by itself: the stake leaves the balance when the trade opens and the payout of a win lands a moment after it ends. It counts as L only when the chart agrees, or when the balance stays lower for 2.5 s (max 8 s wait). A rise counts W at once.
- A balance that jumps by more than half is treated as an OCR misread and the chart decides.
- Chart fallback: a 1-pixel move now counts (it needed 2 px before, so short trades were often counted as neither W nor L).
- The log line still shows how each trade was judged: `bal`, `chart` or `paper`.

## v4.0 - early follow entry (decide on a proper-size body, not a super long one)
- **Problem:** when the previous candle was a confident move and the live candle was also going the same way, the bot still waited (for the next candle, or until the live candle became very long, 0.9+ ATR) before deciding.
- **New entry `Gut follow`:** fires as soon as the live candle is a *proper-size* body, below the long-candle size, when all of this holds: the previous closed candle was a real body the same way, the past candles say CONTINUE (not tired, not flipping), the live body reached the mode minimum, the body share is high, the against-wick is small, it gave little back, price speed is not turning / stalling / dead, the candle is on pace to become a proper long candle, there is room before the recent high / low, the higher-timeframe trend agrees (SAFE: strictly), and Forming.kt is happy (settled, not flipping around its open).
- **Still not chasing:** above the long-candle size the existing `Gut long` rules apply; above 1.7 ATR it never chases.
- **Classic-signal conflict no longer silences the live read:** only `Gut follow` may still act then, and it needs a higher conviction (+0.05).
- **Per mode:**

| | SAFE | BALANCED | RISKY |
|---|---|---|---|
| Live body needed (ATR) | 0.42 | 0.32 | 0.24 |
| Previous candle body needed (ATR) | 0.55 | 0.45 | 0.35 |
| Max give-back | 18% | 25% | 33% |
| Conviction needed | 0.80 | 0.70 | 0.60 (raised after losses) |

## v4.1 - keep long consistent candles, avoid choppy small-candle patterns (Rhythm.kt)
- **Problem:** the quality check called any candle bigger than 2.5x the median "Spike candle - unsafe" and a forming candle bigger than 2.2x "Fast move - unsafe". In a market with a run of long consistent candles that blocked the trade, lowered the quality score, and after ~5 s the market was dumped as "very risky". Meanwhile the small mixed candles that follow a run (flipping colours, overlapping, going nowhere) passed.
- **Long consistent candles are kept:** a big candle is a trend, not a spike, when it is mostly body, has a clean wick against the move and has a same-colour neighbour (the one before it, the one after it, or the forming one). Size is still capped (4.5x the median closed, 4x live), so a real spike, a candle with a huge wick, or one followed by the opposite colour still blocks. The same rule is used for the quality score, the "uneven candle sizes" penalty and `Potential`.
- **Choppy pattern (changed in v4.2):** see below.
- Checked on synthetic candle sequences only (long runs, isolated spikes, wicks, pullbacks, slow trends, chop). Not compiled or run on a live chart.

## v4.2 - choppy is fine when long and short candles are mixed; no more market switching because of chop
- The v4.1 chop rule was part of the market quality block, so it counted as a poor / risky market and made the bot change market too often. It is removed from there.
- Chop now only applies when the last 8 closed candles are ALL short (no long candle among them; a mix of long and short candles is normal and is traded). When it applies it only skips that one entry (`WAIT only short candles going nowhere`); it never starts a market change. Markets made only of short candles are still handled by the existing short-candle scan.
- Two fresh solid candles in the same direction still cancel it at once. The long-consistent-candle fix from v4.1 is unchanged.

## v4.3 - leave a market when its pattern turns ugly (and a few safety rails)
- **Ugly-pattern detector (`Rhythm.ugly`)**: scores the last 10 closed candles on colour flips, how little the closes progress (ER), overlap between neighbours, wick share and long-candle whipsaws. 6+ points = ugly. A mix of long and short candles that still goes somewhere scores low. Two fresh solid candles in one direction cancel it.
- **Leaky meter instead of a strict timer**: the old "must stay bad for N seconds in a row" timers were reset by the forming candle flickering, so the bot rarely left. Now ugly time (ugly pattern, risky quality, or going back and forth) fills a meter that drains at half speed when the pattern is fine. 12 s of ugliness = change market (6 s after a loss on this market).
- **After a loss**: change market at once if the pattern is ugly, or after 2 losses in a row.
- **New markets**: a market whose candles look ugly while observing is rejected.
- **No entry against a big run** (4+ ATR over 15 candles) until 2 fresh solid candles the other way confirm the reversal. This is the "BUY at the bottom of a down run" loss in the EUR/TRY chart. It only skips the entry and never changes the market.
- Checked on synthetic sequences only; not compiled or run on a live chart.

## Version 4.4 — Human Intelligence context layer

- Adds `HumanIntel` to classify trending, ranging, transitional, unstable, and insufficient-data conditions.
- Adds a forming-candle read based on body size relative to ATR, close location, and opposing wick share. This is descriptive context, not a standalone trade signal.
- Preserves markets with demonstrated directional potential when short-term chop or wick filters would otherwise reject them.
- Keeps hard safety blocks for isolated spikes and unusually fast live candles.
- Keeps the existing overlay and decision flow; this release does not add automatic real-money execution.

Signals remain uncertain. Validate with historical replay and demo/paper testing before relying on them.
