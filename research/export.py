import json, numpy as np, pandas as pd, warnings
warnings.filterwarnings("ignore")
from sklearn.ensemble import HistGradientBoostingRegressor as GB
exec(open("model.py").read().split("pred={}")[0])
cfg=(0.2,0.15,24)
y=np.array([outcome(p,*cfg)[0] for p in E.path])
start=pd.Timestamp("2026-01-01").value//10**6
tr=(E.t<start-3*86400000).values
m=GB(max_depth=3,learning_rate=0.03,max_iter=250,min_samples_leaf=300,l2_regularization=1.0,random_state=0)
m.fit(E.loc[tr,FEAT],np.clip(y[tr],-0.4,0.4))
thr=float(np.quantile(m.predict(E.loc[tr,FEAT]),0.95))
trees=[]
for (p,) in m._predictors:
    n=p.nodes
    trees.append([[-1,float(x["value"])] if x["is_leaf"] else [int(x["feature_idx"]),float(x["num_threshold"]),int(x["left"]),int(x["right"]),int(x["missing_go_to_left"])] for x in n])
json.dump(dict(features=FEAT,base=float(np.ravel(m._baseline_prediction)[0]),threshold=max(thr,0.0),trees=trees),
          open("/home/claude/Meridian/app/src/main/assets/model.json","w"),separators=(",",":"))
# rows used to check the app's copy gives the same numbers
s=E[E.year==2026].sample(300,random_state=1)
s=s.assign(pred=m.predict(s[FEAT]))
s[["sym","t"]+FEAT+["pred"]].to_csv("parity.csv",index=False,float_format="%.17g")
print("threshold",thr,"trees",len(trees))
