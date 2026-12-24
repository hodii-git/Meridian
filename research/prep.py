import glob, os, numpy as np, pandas as pd
D="/home/claude/broad/data"
H=24   # 48 hours of 2h bars
def one(f):
    d=pd.read_csv(f,usecols=["open_time","open","high","low","close","quote_volume","trades","taker_buy_quote"])
    if len(d)<100: return None
    d=d.drop_duplicates("open_time").sort_values("open_time")
    # reindex to a regular 2h grid so that rolling windows mean real time
    g=np.arange(d.open_time.iloc[0],d.open_time.iloc[-1]+1,7200000)
    d=d.set_index("open_time").reindex(g)
    c,h,l,o,q=d.close,d.high,d.low,d.open,d.quote_volume
    x=pd.DataFrame(index=g)
    x["qv24"]=q.rolling(12,min_periods=10).sum()
    x["r24"]=c/c.shift(12)-1
    x["r2"]=c/c.shift(1)-1
    x["r6"]=c/c.shift(3)-1
    x["r72"]=c/c.shift(36)-1
    x["r7d"]=c/c.shift(84)-1
    hi24=h.rolling(12,min_periods=10).max()
    x["off_high"]=c/hi24-1
    x["since_high"]=h.rolling(12,min_periods=12).apply(lambda a:11-np.argmax(a),raw=True)
    x["vol_fade"]=q.rolling(2).mean()/q.rolling(12,min_periods=10).max()
    x["vol_vs_week"]=x.qv24/(q.rolling(84,min_periods=40).mean()*12)
    buy=d.taker_buy_quote/q.replace(0,np.nan)
    x["buyers"]=buy; x["buyers_chg"]=buy-buy.rolling(12,min_periods=10).mean()
    rng=(h-l).replace(0,np.nan)
    x["wick"]=(h-np.maximum(o,c))/rng
    x["wick6"]=x.wick.rolling(3).mean()
    x["range24"]=(rng/c).rolling(12,min_periods=10).mean()
    x["trade_size"]=(q/d.trades.replace(0,np.nan))/(q.rolling(84,min_periods=40).sum()/d.trades.rolling(84,min_periods=40).sum())
    x["age_days"]=np.arange(len(g))/12
    return x,d
