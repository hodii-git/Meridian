# Meridian 15

Personal Binance USDS-M futures bot for Android. Starts on testnet; the live switch is on the Bot tab.

## Strategy
Once a day, just after 00:00 UTC, it averages seven long/short sleeves:
- 7, 14 and 30 day volatility-adjusted momentum on the 30 most traded coins (weights smoothed over 7 days)
- 30 day funding carry on the same 30 coins (smoothed over 7 days)
- 7 day funding carry on the 120 most traded coins
- buyer pressure (share of value from aggressive buyers over 7, 14 and 30 days) on the top 30
- buyer pressure on the top 120

Each buys the top fifth and shorts the bottom fifth.

Each coin then gets a confidence score, 0-100: how large its combined vote is compared with the day's other
coins. Only scores above 65 open, with more money on stronger votes (at most 15% of equity per coin).
There is no limit on positions; tests averaged 39 and peaked at 48.
Tested to Oct 2026: 2021-22 +114%, 2023-24 +110%, 2025 +115%, 2026 +51%, May-Aug 2026 +1%, worst drop 15%.
(Without the score: +96%, +78%, +100%, +38%, +1%, 12%.) Picked after trying about 50 versions on these years.

**Live safety net.** On every finished 2 hour candle it closes a coin that has reversed badly (24 average candle ranges from its best price, or 10 ranges under water with the short trend against it) and reopens it if the move recovers. It works only while the bot is running, and the Backtest tab does not include it. Tested on 2 hour candles to 19 Nov 2026, without then with it: 2021-22 +118% / +129%, 2023-24 +112% / +129%, 2025 +118% / +122%, 2026 to Oct +48% / +44%, May-Aug 2026 +1% / +2%, worst drop 15% / 16%. November uses estimated funding.

Positions are 95% of the tested weights, isolated, 1x.
No per-coin stops (the test had none). A 30% drawdown closes the bot's positions and halts.

The whole book is made smaller when its own last 10 days swung harder than 30% a year, and is never made bigger.

In research, against the earlier five-sleeve version: 2025 +100% (was +110%), 2026 to Oct +37% (was +24%),
May-Aug 2026 +1% (was -11%), worst drop 2021 to Oct 2026 12% (was 18%). The buyer signal was added after
looking at these years, so treat it as unproven. The table below is for the earlier version.

## Test results (`research/meridian_momentum_backtest.py`)
2021 +111%, 2022 +1%, 2023 +26%, 2024 +32%, 2025 +110%, 2026 to October +25% (worst drop 18%).
**Not guaranteed.** The blend was picked from 144 variants on 2021-2025. May to August 2026 all lost.
Liquidations are not simulated and one coin can reach 35% of equity.

The app's weights matched the script's on all 30 days from 1 to 30 October 2026.

## Before installing
Close the old version's positions. This one will not manage them.
The Backtest tab runs the same `Strategy.weights` as the bot.

## Run
Save Demo Trading API keys, use **One-way** position mode, allow background running, press Start.
