"""1 minute test of 'today's top movers' on Binance USDT futures, delisted pairs included.
Run: python test_1min.py   (needs internet, numpy, pandas). Re-run to resume."""
import io, os, re, json, time, zipfile, urllib.request, urllib.error
from concurrent.futures import ThreadPoolExecutor
import numpy as np, pandas as pd

START, END = "2020-01", "2026-11"
OUT = "results_1min"
LIST = "https://s3-ap-northeast-1.amazonaws.com/data.binance.vision"
BASE = "https://data.binance.vision"
PREFIX = "data/futures/um/monthly/klines/"
HOLDS, STOP, COSTS, DAY = [5, 15, 60, 240, 900], 0.10, [0.002, 0.004], 1440

def get(url):
    for i in range(5):
        try:
            with urllib.request.urlopen(url, timeout=60) as r:
                return r.read()
        except urllib.error.HTTPError as e:
            if e.code == 404: return None      # coin not listed that month
            if i == 4: raise
        except Exception:
            if i == 4: raise
        time.sleep(2 ** i)

def symbols():
    out, marker = [], ""
    while True:
        x = get(f"{LIST}?delimiter=/&prefix={PREFIX}&marker={marker}").decode()
        p = re.findall(r"<Prefix>%s([^<]+)/</Prefix>" % PREFIX, x)
        out += p
        if "<IsTruncated>true</IsTruncated>" not in x: break
        marker = PREFIX + p[-1] + "/"
    return [s for s in out if s.endswith("USDT")]

def load(sym, month):
    raw = get(f"{BASE}/{PREFIX}{sym}/1m/{sym}-1m-{month}.zip")
    if raw is None: return None
    z = zipfile.ZipFile(io.BytesIO(raw))
    d = pd.read_csv(z.open(z.namelist()[0]), header=None, usecols=range(6), dtype=str)
    if not d.iloc[0, 0].isdigit(): d = d.iloc[1:]      # header row
    d = d.astype(float)
    d.columns = ["t", "o", "h", "l", "c", "v"]
    d.index = (d.t // 60000).astype("int64")
    return d[~d.index.duplicated()]

def month_data(syms, month):
    with ThreadPoolExecutor(16) as ex:
        res = ex.map(lambda s: (s, load(s, month)), syms)
        return {s: d for s, d in res if d is not None}

def matrices(months):
    cols = sorted(set().union(*months))
    idx = np.unique(np.concatenate([d.index.values for m in months for d in m.values()]))
    idx = np.arange(idx[0], idx[-1] + 1)
    M = {}
    for f in "ohlcv":
        a = np.full((len(idx), len(cols)), np.nan, np.float32)
        for m in months:
            for j, s in enumerate(cols):
                if s in m: a[m[s].index.values - idx[0], j] = m[s][f].values
        M[f] = a
    return idx, cols, M

def trade(o, h, l, c, i, side, hold):
    """Enter at next minute's open; 10% stop; otherwise exit after `hold` minutes."""
    e = i + 1
    if e >= len(o) or not np.isfinite(o[e]): return None
    entry, end = o[e], min(e + hold, len(o))
    stop = entry * (1 - side * STOP)
    adverse = l[e:end] if side == 1 else h[e:end]
    hit = np.flatnonzero(adverse <= stop if side == 1 else adverse >= stop)
    if hit.size:
        k = e + hit[0]
        price = min(stop, o[k]) if side == 1 else max(stop, o[k])
        return side * (price / entry - 1), k
    seg = c[e:end]
    last = np.flatnonzero(np.isfinite(seg))[-1]        # delisting: last price seen
    return side * (seg[last] / entry - 1), e + last

def run_month(idx, M, first, last):
    """Signals in [first, last); earlier rows are warm-up, later rows are for exits."""
    c, h, v = (pd.DataFrame(M[k]) for k in "chv")
    ret = (c / c.shift(DAY) - 1).values
    rank = pd.DataFrame(ret).rank(axis=1, ascending=False).values
    high = h.rolling(DAY, min_periods=DAY // 2).max().shift(1).values
    avgv = v.rolling(DAY, min_periods=DAY // 2).mean().shift(1).values
    sig = {
        "top5_new_high": (rank <= 5) & (ret > 0) & (M["c"] > high),
        "volume_surge": (M["v"] > 10 * avgv) & (M["c"] > M["o"] * 1.02),
    }
    rows = []
    in_month = (idx >= first) & (idx < last)
    for name, s in sig.items():
        s = s & in_month[:, None]
        for j in np.flatnonzero(s.any(axis=0)):
            when = np.flatnonzero(s[:, j])
            o, hi, lo, cl = (M[k][:, j] for k in "ohlc")
            for side, label in ((1, "buy"), (-1, "short")):
                for hold in HOLDS:
                    free = 0
                    for i in when:
                        if i < free: continue          # one open trade per coin
                        r = trade(o, hi, lo, cl, i, side, hold)
                        if r is None: continue
                        rows.append((name, label, hold, float(r[0])))
                        free = r[1] + 1
    return rows

def summarise():
    files = sorted(f for f in os.listdir(OUT) if f.endswith(".csv"))
    parts = []
    for f in files:
        d = pd.read_csv(os.path.join(OUT, f))
        d["period"] = "2020-21" if f < "2022" else "2022-24" if f < "2025" else "2025-26"
        parts.append(d)
    d = pd.concat(parts)
    if d.empty: return print("No trades.")
    g = d.groupby(["signal", "side", "hold_min", "period"]).gross
    t = g.agg(trades="count", gross_avg="mean")
    for cost in COSTS:
        t[f"net_{cost*100:.1f}%"] = t.gross_avg - cost
    t.iloc[:, 1:] = (t.iloc[:, 1:] * 100).round(3)
    t.to_csv("summary_1min.csv")
    print("\nAverage % per trade (not account return; funding not included)\n")
    print(t.to_string())

def main():
    os.makedirs(OUT, exist_ok=True)
    syms = symbols()
    print(len(syms), "USDT pairs")
    months = [str(p) for p in pd.period_range(START, END, freq="M")]
    cache = {}
    for n, m in enumerate(months):
        path = os.path.join(OUT, m + ".csv")
        if os.path.exists(path): continue
        want = months[max(n - 1, 0): n + 2]
        cache = {k: cache[k] if k in cache else month_data(syms, k) for k in want}
        present = [cache[k] for k in want if cache[k]]
        rows = []
        if cache[m]:
            idx, cols, M = matrices(present)
            first = int(pd.Timestamp(m + "-01").timestamp() // 60)
            last = int((pd.Timestamp(m + "-01") + pd.offsets.MonthBegin(1)).timestamp() // 60)
            keep = (idx >= first - 2 * DAY) & (idx < last + max(HOLDS) + 2)
            idx, M = idx[keep], {k: a[keep] for k, a in M.items()}
            rows = run_month(idx, M, first, last)
        pd.DataFrame(rows, columns=["signal", "side", "hold_min", "gross"]).to_csv(path + ".tmp", index=False)
        os.replace(path + ".tmp", path)
        print(m, "done:", len(rows), "trades", flush=True)
    summarise()

if __name__ == "__main__":
    main()
