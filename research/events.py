import glob, os, numpy as np, pandas as pd
from prep import *
X={}; P={}
for f in sorted(glob.glob(D+"/*.csv")):
    r=one(f)
    if r is None: continue
    s=os.path.basename(f)[:-4]; X[s],P[s]=r
print(len(X),"coins")
r24=pd.DataFrame({s:x.r24.where(x.qv24>5e6) for s,x in X.items()}).sort_index()
rank=r24.rank(axis=1,ascending=False)
up=(r24>0).sum(axis=1)/r24.notna().sum(axis=1)
btc=P["BTCUSDT"].close
btc_r24=btc/btc.shift(12)-1; btc_trend=btc/btc.rolling(2400,min_periods=1200).mean()-1
rows=[]
for s,x in X.items():
    d=P[s]; rk=rank[s].reindex(x.index)
    top=(rk<=10)&(x.r24>0.10)
    if not top.any(): continue
    e=x[top].copy(); e["rank"]=rk[top]; e["sym"]=s; e["t"]=e.index
    e["new_entry"]=(~top.shift(1,fill_value=False).rolling(12,min_periods=1).max().astype(bool))[top]
    e["breadth"]=up.reindex(e.index); e["btc_r24"]=btc_r24.reindex(e.index); e["btc_trend"]=btc_trend.reindex(e.index)
    o,h,l,c=(d[k].values for k in ["open","high","low","close"])
    pos=np.flatnonzero(top.values)
    path=[]
    for i in pos:
        j=i+1
        if j>=len(o) or not np.isfinite(o[j]):
            path.append((np.nan,)*5+(None,)); continue
        en=o[j]; seg=slice(j,min(j+H,len(o)))
        hh,ll,cc,oo=h[seg],l[seg],c[seg],o[seg]
        ok=np.isfinite(cc); hh,ll,cc,oo=hh[ok],ll[ok],cc[ok],oo[ok]
        c24=cc[min(11,len(cc)-1)]/en-1; c48=cc[-1]/en-1
        path.append((c24,c48,hh.max()/en-1,ll.min()/en-1,en,(np.stack([oo,hh,ll,cc])/en-1).astype(np.float32)))
    for k,n in enumerate(["f24","f48","maxup","maxdown","entry","path"]): e[n]=[p[k] for p in path]
    rows.append(e)
E=pd.concat(rows).dropna(subset=["entry"]).sort_values("t").reset_index(drop=True)
E.to_pickle("events.pkl")
E["year"]=pd.to_datetime(E.t,unit="ms").dt.year
F=E[E.new_entry]
print("moments in top 10:",len(E),"| first entries:",len(F))
def show(g):
    return pd.Series(dict(n=len(g),fell_by_24h=(g.f24<0).mean(),fell_by_48h=(g.f48<0).mean(),median48=g.f48.median(),mean48=g.f48.mean(),
      dropped10=(g.maxdown<=-.10).mean(),dropped20=(g.maxdown<=-.20).mean(),rose10=(g.maxup>=.10).mean(),rose20=(g.maxup>=.2).mean(),rose50=(g.maxup>=.5).mean(),rose100=(g.maxup>=1).mean()))
pd.set_option("display.width",200)
print(F.groupby("year")[["f24","f48","maxup","maxdown"]].apply(show).round(3).to_string())
F=F.assign(size=pd.cut(F.r24,[.1,.2,.3,.5,1,100],labels=["10-20%","20-30%","30-50%","50-100%",">100%"]))
print(F.groupby("size",observed=True)[["f24","f48","maxup","maxdown"]].apply(show).round(3).to_string())
