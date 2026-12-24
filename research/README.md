# Tests behind version 7
The scripts point at local folders from the research machine; change the paths before running.

- `events.py`, `model.py`: momentum exhaustion on 918 Binance futures pairs, 2 hour candles, 2020 to Nov 2026.
  Data: github.com/edigotos/FAST-Trader-Backtest release `dataset-2h-all-usdt-2026-11-20`.
- `export.py`: writes the app's `model.json` (the model used for the 2026 result).
- `test_1min.py`, `run37.py`: top gainers on 1 minute candles (only 37 spot coins were run).
- `week.py`: 13 to 19 Dec 2026, 144 spot coins, 1, 5 and 15 minute candles.

## Walk forward (stop 20%, target 15%, 48 hours, 5% per trade, up to 10 shorts, 0.2% cost)
| Period | Return | Worst drop | With 1% extra cost |
|---|---|---|---|
| 2022-24 (settings chosen here) | +77% | 10% | +28% |
| 2025 (unseen) | +9% | 45% | -63% |
| 2026 to Nov (unseen) | +157% | 20% | +17% |

## One week (13-19 Dec 2026)
"Short when tired" with the 20/15/48h exit averaged +3.6% to +3.9% per trade on all three candle sizes,
on only 34 to 46 trades. That rule is a simple one, not the model in the app.
It has not been tested over the years on 1 minute candles.

Real funding fees are in none of these results.
