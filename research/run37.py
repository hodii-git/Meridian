import os, sys, glob
sys.path.insert(0, "/home/claude/bt")
import numpy as np, pandas as pd, test_1min as t
ROOT = "/home/claude/k"
def load(s, m):
    p = f"{ROOT}/{s}/1m/{m[:4]}/{m[5:]}/{s}USDT_1m_{m}.csv"
    if not os.path.exists(p): return None
    d = pd.read_csv(p, usecols=["timestamp","open","high","low","close","volume"])
    d.columns = list("tohlcv")
    ms = np.where(d.t > 10**14, d.t // 1000, d.t)
    d.index = (ms // 60000).astype("int64")
    return d[~d.index.duplicated()].sort_index()
t.symbols = lambda: sorted(x for x in os.listdir(ROOT) if os.path.isdir(f"{ROOT}/{x}/1m"))
t.month_data = lambda syms, m: {s: d for s in syms if (d := load(s, m)) is not None}
t.OUT = "/home/claude/bt/results37"
os.chdir("/home/claude/bt")
if __name__ == "__main__": t.main()
