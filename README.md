# Meridian 9 (testnet branch)

Personal Binance USDS-M futures bot for Android. **This branch trades testnet (Demo Trading) only.**

## Strategy
Once a day, just after 00:00 UTC, it averages five long/short sleeves:
- 7, 14 and 30 day volatility-adjusted momentum on the 30 most traded coins (weights smoothed over 7 days)
- 30 day funding carry on the same 30 coins (smoothed over 7 days)
- 7 day funding carry on the 120 most traded coins

Each buys the top fifth and shorts the bottom fifth. Positions are 95% of the tested weights, isolated, 1x.
No per-coin stops (the test had none). A 30% drawdown closes the bot's positions and halts.

## Test results (`research/meridian_momentum_backtest.py`)
2021 +111%, 2022 +1%, 2023 +26%, 2024 +32%, 2025 +110%, 2026 to October +25% (worst drop 18%).
**Not guaranteed.** The blend was picked from 144 variants on 2021-2025. May to August 2026 all lost.
Liquidations are not simulated and one coin can reach 35% of equity.

The app's weights matched the script's on all 30 days from 1 to 30 October 2026.

## Before installing
Close the old version's positions. This one will not manage them.
The in-app backtest tab was removed because it tested the old strategy.

## Run
Save Demo Trading API keys, use **One-way** position mode, allow background running, press Start.
