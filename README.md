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

## Strategy (v6)
Daily trend following on 10 coins in one account. Six breakout systems (5 to 90 days) per coin; position
size follows how many are on, smaller for volatile coins. It buys uptrends, and sells short only while
BTC is below its 200-day average. Protective stops rest on Binance. Decisions once a day after 00:00 UTC.
PASS = profitable over 3 years and the last year, profit factor >= 1.2, drawdown < 15%, 30+ trades.
The short rule was chosen AFTER seeing 2025-2026 results, so a pass is not independent evidence.

## Backtest (v16: v6 trader, v15 screens)
Set From, To, balance, leverage (1 to 20) and halts under Backtest settings on the Bot tab. The test replays day by
day and lists every order. It decides on the daily close and fills at the next open, so dates matter but
times of day do not. Funding is a flat 0.01% per 8 hours. Live mode needs a pass on at least 3 years
ending within the last week, with halts off and the saved leverage.

Before installing over v13 to v15, close positions that version opened. v6 manages every position on its
symbols, and the v13 to v15 state is not carried over.

## Safety
- Position size is your own money across all coins (1-95%, default 75), split equally; leverage (1-20) multiplies it. Isolated margin. Signal strength and volatility no longer change size
- 3% daily loss or 15% drawdown closes everything and halts until you reset
- Stops rest on Binance; if one cannot be placed, the position is closed
- The bot buys and sells short. It manages every position on its symbols.
- Small accounts: positions under Binance's minimum order (100 USDT on BTC) are skipped,
  so results will differ from the backtest.

## Limits of what has been proven
- A past result is not a promise. Trend following can lose for a year or more.
- The 10 coins are ones that are large today, which flatters past results.
- The backtest applies the daily-loss and drawdown halts only when you switch them on, and only on daily closes.
- The research used a public copy of Binance candles; the app downloads futures candles, so numbers differ a little.
- The Android screens and service were not compiled or run on a device.
- If the phone is offline, stops remain but do not move. It does not restart after a reboot.
