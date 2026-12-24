# Meridian 7

Personal Binance USDS-M futures bot for Android. No server. **Shorts only, testnet only.**

## Strategy: momentum exhaustion
After each 2 hour candle it ranks all USDT perpetuals by 24 hour change. Among the top 10 gainers
(up more than 10%, over 5 million USDT volume) a trained model picks the ones that look tired, and shorts them.

- 5% of equity per short, at most 10 shorts, 2x isolated margin
- Stop 20% above entry and target 15% below, both on Binance; closed after 48 hours
- 3% daily loss or 15% drawdown closes the bot's shorts and halts until you reset
- It only manages positions it opened

**Not proven.** It made money on 2026 and failed on 2025 (45% drop). See `research/`.
The 15% halt is tighter than the drops seen in testing, so expect it to trigger. The tests did not include the halts.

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
