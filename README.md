# Meridian

Personal Binance USDⓈ-M futures bot for Android. No server.

## Get the APK (can be done from your phone)
1. Create a **private** GitHub repository.
2. Upload everything in this folder, keeping the folder structure (including `.github`).
   A computer is easiest; GitHub's phone web upload does not keep folders.
3. Open **Actions > Build APK**. When it is green, download `meridian-apk`, unzip, install.

The signing key is kept in the Actions cache, so new builds install over old ones.
If the cache expires, uninstall first (positions and stops stay on Binance).
Forgot the app password? Clear the app's data and enter your API keys again.

## First run
1. Create **Demo Trading** API keys on Binance and save them in testnet mode.
2. Futures must be in **One-way** position mode.
3. Tap "Allow running in background". Keep the phone charged and online.
4. Run the backtest, then Start. Leave it on testnet for several weeks.

For live keys: enable Futures only, never withdrawals. Use a separate futures
sub-balance. The bot manages EVERY position on its symbols, including ones you open.

## Strategy (v5)
Daily trend following on 10 coins in one account, long only. Six breakout systems (5, 10, 20, 30, 60,
90 days) per coin; position size follows how many are on, smaller for volatile coins. Exits follow a
rising mid-channel line, with a protective stop on Binance. Decisions once a day after 00:00 UTC.
Rules are fixed, not re-tuned. They were chosen on 2021-2024 data.
PASS = profitable over 3 years AND over the last year, profit factor >= 1.2, drawdown < 15%, 30+ trades.

## Research result (Binance candles to 21 Dec 2026, fees and funding included)
3 years +28.9%, worst drop 9.3%, profit factor 1.89. **Last 365 days -3.4%, so it does not pass.**
With doubled costs and tripled funding: +14.8% over 3 years, -6.9% last year.

## Safety
- No coin above 15% of equity, total exposure capped by the leverage setting, isolated margin
- 3% daily loss or 15% drawdown closes everything and halts until you reset
- Stops rest on Binance; if one cannot be placed, the position is closed
- The bot only buys. It closes any short on its symbols.
- Small accounts: positions under Binance's minimum order (100 USDT on BTC) are skipped,
  so results will differ from the backtest.

## Limits of what has been proven
- A past result is not a promise. Trend following can lose for a year or more.
- The 10 coins are ones that are large today, which flatters past results.
- The backtest omits the daily-loss and drawdown halts.
- The research used a public copy of Binance candles; the app downloads futures candles, so numbers differ a little.
- The Android screens and service were not compiled or run on a device.
- If the phone is offline, stops remain but do not move. It does not restart after a reboot.
