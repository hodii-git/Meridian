# Meridian 7

Personal Binance USDS-M futures bot for Android. No server. **Shorts only.** Starts on testnet; live mode is on the Bot tab and needs you to type LIVE.

## Strategy: momentum exhaustion
After each 2 hour candle it ranks all USDT perpetuals by 24 hour change. Among the top 10 gainers
(up more than 10%, over 5 million USDT volume) a trained model picks the ones that look tired, and shorts them.

- 5% of equity per short, at most 10 shorts, 10x isolated margin by default (1x to 20x in settings)
- Stop 20% above entry, or 80% of the way to liquidation if that is closer (about 7% at 10x), and target 15% below, both on Binance; closed after 48 hours
- 3% daily loss or 15% drawdown closes the bot's shorts and halts until you reset
- It only manages positions it opened

**Not proven.** It made money on 2026 and failed on 2025 (45% drop). See `research/`.
The 15% halt is tighter than the drops seen in testing, so expect it to trigger. The tests did not include the halts.

## Backtest
The Backtest tab replays any date range with compounding, fees, slippage, funding and liquidation. Signals use 2 hour
candles; entries and exits use 2 minute candles built from 1 minute ones. Limits: delisted coins are missing, the
liquidation price is approximate, and the model was trained on data before 2026, so earlier results are inflated.
The research figures were made with much smaller exposure and do not describe 10x.

## Before updating from version 6
Close version 6's positions first. Version 7 will not manage them.

## Get the APK
Open **Actions > Build APK**. When it is green, download `meridian-apk`, unzip, install.

## First run
1. Create **Demo Trading** API keys on Binance and save them in the app.
2. Futures must be in **One-way** position mode.
3. Tap "Allow running in background". Keep the phone charged and online.
4. Press Start. It scans just after each even UTC hour (the scan takes a few minutes).

## Limits
- The Android screens and service have not been compiled or run on a device by the author of this change.
- Testnet prices differ from real ones, and signals come from real market prices.
- A sudden jump can pass a stop. If the phone is offline, stops remain but the 48 hour exit waits.
