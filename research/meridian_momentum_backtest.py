# Data: github.com/DanyangDai2000/crypto-multifactor release data-freeze-2026-10-31 (unpack into ./data). Blend chosen on 2021-2025 only.
import glob,os,numpy as np,pandas as pd,warnings; warnings.filterwarnings("ignore")
K={};F={}
for f in glob.glob("data/raw/klines/*.csv"):
    s=os.path.basename(f)[:-4]
    if not s.endswith("USDT") or s in("USDCUSDT","BUSDUSDT","BTCDOMUSDT","TUSDUSDT","FDUSDUSDT"): continue
    d=pd.read_csv(f); d=d[pd.to_numeric(d.ts,errors="coerce").notna()].astype({"ts":"int64"}).drop_duplicates("ts")
    d.index=pd.to_datetime(d.ts,unit="ms"); K[s]=d
    g=f.replace("klines","funding")
    if os.path.exists(g):
        x=pd.read_csv(g); F[s]=x.groupby(pd.to_datetime(x.calc_time,unit="ms").dt.floor("D")).last_funding_rate.sum()
def P(c): return pd.DataFrame({s:d[c].astype(float) for s,d in K.items()}).sort_index().asfreq("D")
O,H,L,C,Q=P("open"),P("high"),P("low"),P("close"),P("quote_volume")
FU=pd.DataFrame(F).reindex(index=C.index,columns=C.columns).fillna(0)
# held over day t+1 for a decision made at close of day t
nxt=O.shift(-2)/O.shift(-1)-1
last=C.shift(-1)/O.shift(-1)-1
R=nxt.where(nxt.notna(),last).fillna(0)
FN=FU.shift(-1).fillna(0)
# fill single-day holes inside a coin's life (source drops the 1st of some months)
hole=C.isna()&C.shift(1).notna()&C.shift(-1).notna()
C=C.mask(hole,C.shift(1)); O=O.mask(hole,C); H=H.mask(hole,C); L=L.mask(hole,C); Q=Q.mask(hole,Q.shift(1))
nxt=O.shift(-2)/O.shift(-1)-1; last=C.shift(-1)/O.shift(-1)-1
R=nxt.where(nxt.notna(),last).fillna(0)
AGE=C.notna().cumsum()
QV=Q.rolling(30,min_periods=20).mean()
def univ(n,age=30): return C.notna()&(AGE>=age)&(QV.where(AGE>=age).rank(axis=1,ascending=False)<=n)
def pnl(W,cost=0.001):
    W=W.fillna(0)
    turn=(W-W.shift().fillna(0)).abs().sum(axis=1)
    return (W*R).sum(axis=1)-(W*FN).sum(axis=1)-turn*cost
def stats(r):
    eq=(1+r).cumprod()
    return dict(ret=eq.iloc[-1]-1,dd=(1-eq/eq.cummax().clip(lower=1)).max(),sh=r.mean()/r.std()*365**.5 if r.std()>0 else 0)
def norm(m): return m.div(m.sum(axis=1).replace(0,np.nan),axis=0).fillna(0)
C_={}
def xs(score,U,q,side):
    s=score.where(U); r=s.rank(axis=1,pct=True)
    lo=norm((r<=q).astype(float)); hi=norm((r>1-q).astype(float))
    return {"ls":0.5*hi-0.5*lo,"short":-0.5*lo,"long":0.5*hi}[side]
ret=C.pct_change(fill_method=None)
for n in (30,60,120):
    U=univ(n)
    for hold in (1,7):
        h=lambda W:W.rolling(hold,min_periods=1).mean()
        for lb in (7,14,30,60,90):
            C_[f"mom lb{lb} top{n} h{hold}"]=h(xs(C/C.shift(lb)-1,U,0.2,"ls"))
            C_[f"momVol lb{lb} top{n} h{hold}"]=h(xs((C/C.shift(lb)-1)/ret.rolling(30).std(),U,0.2,"ls"))
        for lb in (3,7,30):
            C_[f"carry lb{lb} top{n} h{hold}"]=h(xs(-FU.rolling(lb).mean(),U,0.2,"ls"))
        for lb in (14,30,60):
            C_[f"lowvol lb{lb} top{n} h{hold}"]=h(xs(-ret.rolling(lb).std(),U,0.2,"ls"))
    for lb in (10,20,50,100):
        sig=np.sign(C-C.rolling(lb).mean()).where(U)
        vol=(ret.rolling(30).std()*365**.5).clip(lower=0.3)
        for side,sg in (("ls",sig),("long",sig.clip(lower=0))):
            C_[f"trend-{side} ma{lb} top{n}"]=(sg*(0.3/vol)/n).fillna(0)
for th in (0.15,0.25,0.4):
    for hold in (2,5,10):
        for n in (120,300):
            ev=(ret>th)&univ(n,14)
            W=-(ev.astype(float).rolling(hold,min_periods=1).max())*0.05
            W=W.div((W.abs().sum(axis=1)).clip(lower=1),axis=0)
            C_[f"fade th{th} h{hold} top{n}"]=W
for age in (30,90,180):
    new=C.notna()&(AGE>=8)&(AGE<=age)&(QV>2e6)
    W=-0.5*norm(new.astype(float)); hedge=-W.sum(axis=1)
    C_[f"newlist-short {age}d unhedged"]=W.clip(lower=-0.05)
    W2=W.clip(lower=-0.05).copy(); W2["BTCUSDT"]=W2["BTCUSDT"]-W2.sum(axis=1)
    C_[f"newlist-short {age}d btchedge"]=W2
PICK=["momVol lb7 top30 h7","momVol lb14 top30 h7","momVol lb30 top30 h7","carry lb30 top30 h7","carry lb7 top120 h1"]
W=sum(C_[k].reindex(columns=C.columns).fillna(0) for k in PICK)/len(PICK)
def show(label,r):
    s=stats(r); m=(1+r).resample("MS").prod()-1
    print(f"{label:28s} return {s['ret']*100:7.1f}%  worst drop {s['dd']*100:5.1f}%  sharpe {s['sh']:.2f}  losing months {(m<0).sum()}/{len(m)}")
for cost in (0.001,0.003):
    print(f"-- cost {cost*100}% per side")
    r=pnl(W,cost)
    for y in range(2021,2027): show(f"{y}"+(" (UNSEEN, to Oct)" if y==2026 else ""),r[str(y)])
    show("2021-2025",r["2021":"2025"])
r=pnl(W); print("\n2026 months:",{d.strftime('%b'):round(float(v)*100,1) for d,v in ((1+r["2026"]).resample("MS").prod()-1).items()})
print("\n2026 each part:")
for k in PICK: show(k,pnl(C_[k])["2026"])
for L in (2,3,5):
    x=pnl(W*L); show(f"{L}x 2021-2026",x["2021":])
print("avg gross",round(float(W["2021":].abs().sum(axis=1).mean()),2),"max single weight",round(float(W.abs().max().max()),3))
