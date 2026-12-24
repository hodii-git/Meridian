import numpy as np, pandas as pd, warnings
from sklearn.ensemble import HistGradientBoostingRegressor as GB
warnings.filterwarnings("ignore")
E=pd.read_pickle("events.pkl"); E["year"]=pd.to_datetime(E.t,unit="ms").dt.year
FEAT="r24 r2 r6 r72 r7d off_high since_high vol_fade vol_vs_week buyers buyers_chg wick wick6 range24 trade_size age_days rank breadth btc_r24 btc_trend".split()
E["qv"]=np.log(E.qv24); FEAT.append("qv")
SLIP=0.005
def outcome(p,stop,tp,hold):
    o,h,l,c=p
    n=min(hold,p.shape[1])
    for k in range(n):
        if h[k]>=stop: return -max(stop,o[k])-SLIP, k     # stop checked first (worst case)
        if tp and l[k]<=-tp: return -min(-tp,o[k]), k
    return -c[n-1], n-1
CONFIGS=[(s,tp,hold) for s in (0.10,0.20,0.30) for tp in (None,0.15) for hold in (12,24)]
pred={}; thr={}
for cfg in CONFIGS:
    r=[outcome(p,*cfg) for p in E.path]
    y=np.array([a for a,b in r]); E[f"y{cfg}"]=y; E[f"k{cfg}"]=[b for a,b in r]
    pr=np.full(len(E),np.nan); th={}
    for Y in range(2022,2027):
        start=pd.Timestamp(f"{Y}-01-01").value//10**6
        tr=(E.t<start-3*86400000).values; te=(E.year==Y).values
        m=GB(max_depth=3,learning_rate=0.03,max_iter=250,min_samples_leaf=300,l2_regularization=1.0,random_state=0)
        m.fit(E.loc[tr,FEAT],np.clip(y[tr],-0.4,0.4))
        pr[te]=m.predict(E.loc[te,FEAT]); th[Y]=np.quantile(m.predict(E.loc[tr,FEAT]),[0.8,0.9,0.95])
    pred[cfg]=pr; thr[cfg]=th

def portfolio(S,cfg,cost=0.002,extra=0.0,size=0.05,maxpos=10):
    """One account, each short = size x equity, worst-case marking at each 2h close."""
    S=S.sort_values(["t","p"],ascending=[True,False])
    cash=1.0; op=[]; trades=[]; curve=[]; busy={}
    byt={t:g for t,g in S.groupby("t")}
    if not byt: return None
    for t in range(int(S.t.min()),int(S.t.max())+27*7200000,7200000):
        for x in op[:]:
            k=(t-x["t"])//7200000-1
            if k>=x["k"]:
                pnl=x["n"]*(x["y"]-cost-extra); cash+=pnl; trades.append(x["y"]-cost-extra); op.remove(x)
        open_pnl=0
        for x in op:
            k=int((t-x["t"])//7200000-1)
            if k>=0: open_pnl+=x["n"]*-float(x["path"][3][min(k,x["path"].shape[1]-1)])
        eq=cash+open_pnl; curve.append((t,eq))
        if t in byt:
            for r in byt[t].itertuples():
                if len(op)>=maxpos: break
                if busy.get(r.sym,0)>t: continue
                k=int(getattr(r,"K")); busy[r.sym]=t+(k+2)*7200000
                op.append(dict(t=t,k=k,y=r.Y,n=size*eq,path=r.path))
    eq=pd.Series(dict(curve)); tr=np.array(trades)
    return dict(trades=len(tr),win=(tr>0).mean(),avg=tr.mean(),ret=eq.iloc[-1]-1,maxdd=(1-eq/eq.cummax()).max())
def select(cfg,q,years):
    m=E.year.isin(years).values
    lim=E.year.map({Y:v[q] for Y,v in thr[cfg].items()}).values
    s=E[m & (pred[cfg]>=lim) & (pred[cfg]>0)].copy()
    s["Y"]=s[f"y{cfg}"]; s["K"]=s[f"k{cfg}"]; s["p"]=pred[cfg][s.index]
    return s
dev=[2022,2023,2024]
res=[]
for cfg in CONFIGS:
    for q in range(3):
        s=select(cfg,q,dev)
        if len(s)<100: continue
        r=portfolio(s,cfg)
        if r["trades"]>=150: res.append((r["ret"]/max(r["maxdd"],0.05),cfg,q,r))
res.sort(key=lambda a:-a[0])
print("TOP SETTINGS ON 2022-24 (stop, take-profit, hold bars), top-share")
for a in res[:5]: print(a[1],["20%","10%","5%"][a[2]],{k:round(float(v),3) for k,v in a[3].items()})
_,cfg,q,_=res[0]
pd.to_pickle((cfg,q),"best.pkl")
print("\nCHOSEN",cfg,["20%","10%","5%"][q])
def line(name,s,**kw):
    r=portfolio(s,cfg,**kw)
    print(f"{name:34s}",{k:round(float(v),3) for k,v in r.items()} if r else None)
for label,yrs in [("2022-24",dev),("2025",[2025]),("2026",[2026])]:
    s=select(cfg,q,yrs); print("\n==",label)
    line("model, cost 0.2%",s); line("model, cost 0.4%",s,cost=0.004); line("model, 0.2% + 1% funding",s,extra=0.01)
    b=E[E.year.isin(yrs)&E.new_entry].copy(); b["Y"]=b[f"y{cfg}"]; b["K"]=b[f"k{cfg}"]; b["p"]=b.r24
    line("short every new top 10 (no model)",b)
s=select(cfg,q,[2025,2026])
up=s.maxup.values
print("\nSelected 2025-26 moments, biggest rise within 48h after entry (ignoring stop):")
for L,d in [(1,.99),(2,.49),(3,.32),(5,.19),(10,.09),(20,.04)]:
    print(f"  {L}x leverage: liquidation distance ~{d:.0%}, reached on {(up>=d).mean():.1%}")
# did the price gap straight through the stop
st=cfg[0]; gaps=[p[0][k]-st for p,k,y in zip(s.path,s.K,s.Y) if y<-st-SLIP-1e-6]
print("gaps through stop:",len(gaps),"worst extra",round(float(max(gaps,default=0)),3))
