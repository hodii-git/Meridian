import glob, numpy as np, pandas as pd
M=1440
start=pd.Timestamp("2026-12-13").value//60_000_000_000; end=start+7*M
idx=np.arange(start-2*M,end)
C={}
for d in sorted(glob.glob("/home/claude/all/*/1m/2026/12")):
    s=d.split("/")[4]; f=glob.glob(d+"/**/*.csv",recursive=True)
    x=pd.read_csv(f[0],usecols=["timestamp","open","high","low","close","quote_volume"])
    ms=np.where(x.timestamp>10**14,x.timestamp//1000,x.timestamp); x.index=ms//60000
    C[s]=x[~x.index.duplicated()].reindex(idx)
syms=list(C); A={k:np.stack([C[s][k].values for s in syms],1) for k in ["open","high","low","close","quote_volume"]}
def walk(j,i,side,stop,tp,hold):
    if i>=len(idx) or not np.isfinite(A["open"][i,j]): return None
    en=A["open"][i,j]; e=min(i+hold,len(idx))
    o,h,l,c=(A[k][i:e,j]/en-1 for k in ["open","high","low","close"])
    bad=h>=stop if side<0 else l<=-stop; good=l<=-tp if side<0 else h>=tp
    hit=np.flatnonzero(bad|good)
    if hit.size:
        k=hit[0]
        if bad[k]: px=max(stop,o[k]) if side<0 else min(-stop,o[k])
        else: px=min(-tp,o[k]) if side<0 else max(tp,o[k])
        return side*px, i+k, False
    last=np.flatnonzero(np.isfinite(c))[-1]
    return side*c[last], i+last, (i+hold>len(idx))
out=[]; seen=set()
for tf in (1,5,15):
    g=(idx-idx[0])//tf
    R={k:pd.DataFrame(A[k]).groupby(g).agg(f) for k,f in [("open","first"),("high","max"),("low","min"),("close","last")]}
    q=pd.DataFrame(A["quote_volume"]).groupby(g).sum(min_count=1)
    n=M//tf; c=R["close"]
    r24=c/c.shift(n)-1; r24=r24.where(q.rolling(n,min_periods=n//2).sum()>1e6)
    top=(r24.rank(axis=1,ascending=False)<=10)&(r24>0.10)
    hi=R["high"].rolling(n,min_periods=n//2).max()
    rules={"buy new high":(top&(c>hi.shift(1)),1),
           "short on entering top 10":(top&~top.shift(1,fill_value=False),-1),
           "short when tired":(top&(c<=hi*0.95)&(c<R["open"])&(q<0.5*q.rolling(n,min_periods=n//2).max()),-1)}
    for name,(sig,side) in rules.items():
        S=sig.values
        for ex,(stop,tp,hold) in {"20/15/48h":(.2,.15,2880),"5/5/4h":(.05,.05,240)}.items():
            res=[]
            for j in range(len(syms)):
                free=0
                for b in np.flatnonzero(S[:,j]):
                    i=(b+1)*tf
                    if idx[0]+i<start or i<free: continue
                    r=walk(j,i,side,stop,tp,hold)
                    if r is None: continue
                    res.append((r[0]-.002,(i)//M-2,r[2])); free=r[1]+1; seen.add(syms[j])
            p=np.array([a for a,_,_ in res])
            days=pd.DataFrame(res,columns=["p","day","cut"])
            out.append((f"{tf}m",name,ex,len(p),round((p>0).mean()*100),round(p.mean()*100,2),int((days.groupby("day").p.mean()>0).sum()),int(days.cut.sum())))
print(len(syms),"coins |",len(seen),"distinct coins traded")
print(pd.DataFrame(out,columns="tf rule exit trades win% avg_net% good_days cut_short".split()).to_string(index=False))
