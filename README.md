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

## Strategy
4h Donchian breakout, EMA-200 trend filter, ATR stop and trailing stop.
Parameters are chosen by walk-forward: tuned on one year, scored on the next 90 unseen days.
PASS = at least 30 trades, positive return, profit factor >= 1.2, drawdown < 25%.

## Safety
- 0.5% of equity at risk per trade, 2x leverage cap, isolated margin, max 2 positions
- 3% daily loss or 15% drawdown closes everything and halts until you reset
- Stops rest on Binance; if one cannot be placed, the position is closed

## Limits of what has been proven
- No edge is proven until the backtest passes on real data, and even then it may stop working.
- The backtest tests one symbol at a time and omits the daily/drawdown halts,
  the two-position cap and the price-ran-away filter.
- The Android screens and service have not been compiled or run on a device yet.
- If the connection drops just after an entry, that position has no stop until it returns.
- Deposits or withdrawals while running can distort the loss limits.
- Stops can fill worse than their trigger. Loss per trade can exceed the target.
- If the phone is offline, stops remain but do not trail. A swiped-away or
  battery-killed app may not restart, and it does not restart after a reboot.
