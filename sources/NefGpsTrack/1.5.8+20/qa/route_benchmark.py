import math, random,sys,statistics
from pathlib import Path
root=Path(__file__).resolve().parents[1]
sys.path.insert(0,str(root/'windows'))
import smoothing

def synthetic(kind,seed):
    rng=random.Random(seed)
    rows=[];truth=[]
    for i in range(41):
        x=15*i;y=0;speed=1.5
        if kind=='stop':x=0;speed=0
        if kind=='turn':x=min(i,20)*15;y=max(i-20,0)*15
        if kind=='return':x=min(i,40-i)*15
        if kind=='drive':x=i*250;speed=25
        if kind=='outage' and i>=21:x+=20000
        truth.append((x,y))
        x+=rng.gauss(0,3);y+=rng.gauss(0,3)
        if kind=='burst' and 18<=i<=22:y+=180
        if kind=='spike' and i==20:y+=rng.uniform(130,400)
        rows.append(dict(t=i*10000+(600000 if kind=='outage' and i>=21 else 0),
                       lat=y/111195.08,lon=x/111195.08,hacc=5,speed=speed,provider='gps'))
    return rows,truth

def compare(fn):
    for kind in ['walk','stop','turn','return','drive','spike','burst','outage']:
        err=[]
        for seed in range(100,150):
            rows,truth=synthetic(kind,seed)
            err.extend(math.hypot(lat*111195.08-y,lon*111195.08-x) for (lat,lon),(x,y) in zip(fn(rows),truth))
        print(kind,'RMSE %.3f max %.3f'%(math.sqrt(statistics.mean(v*v for v in err)),max(err)))

if __name__=='__main__':
    if len(sys.argv)>1:
        import runpy
        compare(runpy.run_path(sys.argv[1])['_fit'])
    compare(smoothing._fit)
