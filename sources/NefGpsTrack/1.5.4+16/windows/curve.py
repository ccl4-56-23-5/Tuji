"""Shape-preserving C1 Hermite curve, parameterized by UTC milliseconds.

四维曲线：时间 t → (纬度, 展开后的经度, 海拔)，三条轴都用同一套保形 Hermite。

海拔轴单独存放为一条子曲线 `alt`，只以海拔已知的结点为节点：这样中间缺失海拔的
时段仅在前后已知海拔间隔不超过 120 秒时插值；更长缺口与两端之外返回 None。
整条轨迹一个海拔都没有时 `alt` 为 None，海拔恒为 None。

系数是每毫秒的导数。经度先按短路径展开再拟合，输出时归一到 [-180,180)。
"""
import bisect
import math
from altitude import MAX_ALTITUDE_GAP_MS, deduplicate_points

VERSION = 'pchip-4d-v4'
POSITION_GAP_MS = 120_000


def slopes(t, y):
    n = len(t)
    m = [None] * n
    start = 0
    while start < n:
        if y[start] is None:
            start += 1
            continue
        end = start + 1
        while end < n and y[end] is not None:
            end += 1
        if end - start == 1:
            m[start] = 0.0
        else:
            h = [t[i+1]-t[i] for i in range(start, end-1)]
            d = [(y[i+1]-y[i])/h[i-start] for i in range(start, end-1)]
            m[start], m[end-1] = d[0], d[-1]
            for i in range(1, len(d)):
                w1, w2 = 2*h[i]+h[i-1], h[i]+2*h[i-1]
                m[start+i] = (w1+w2)/(w1/d[i-1]+w2/d[i]) if d[i-1]*d[i] > 0 else 0.0
            if len(d) > 1:
                for k, a, b, ha, hb in ((start,d[0],d[1],h[0],h[1]),(end-1,d[-1],d[-2],h[-1],h[-2])):
                    v = ((2*ha+hb)*a-ha*b)/(ha+hb)
                    m[k] = 0.0 if v*a <= 0 else (3*a if a*b <= 0 and abs(v)>abs(3*a) else v)
        start = end
    return m


def _axis(times, values):
    """一条独立轴的自描述曲线；values 里不允许有 None。"""
    return dict(times=list(times), values=list(values), slopes=slopes(list(times), list(values)))


def _value(axis, time):
    if not axis:
        return None
    t = axis['times']
    if not t or time < t[0] or time > t[-1]:
        return None
    i = bisect.bisect_left(t, time)
    if i < len(t) and t[i] == time:
        return axis['values'][i]
    a, b = i-1, i
    h = t[b]-t[a]
    if h > axis.get('maxGapMs', float('inf')):
        return None
    u = (time-t[a])/h
    y, m = axis['values'], axis['slopes']
    return (2*u**3-3*u*u+1)*y[a]+(u**3-2*u*u+u)*h*m[a]+(-2*u**3+3*u*u)*y[b]+(u**3-u*u)*h*m[b]


def gap_evidence(ps,t,axes):
    """An outage is a longer-than-local sampling interval, never an extra GPS fix."""
    gaps={}
    for i in range(1,len(t)-2):
        span=(t[i+1]-t[i])/1000
        left=(t[i]-t[i-1])/1000
        right=(t[i+2]-t[i+1])/1000
        if min(left,right)<=0 or max(left,right)>60 or span<1.6*max(left,right) or span>300:
            continue
        block=ps[i-1:i+3]
        if any(p.get('hacc') is None or p['hacc']>25 for p in block):
            continue
        scale=111195.08
        sx=scale*math.cos(math.radians(ps[i]['lat']))
        def vector(k,seconds):
            return ((axes[1][k+1]-axes[1][k])*sx/seconds,
                    (axes[0][k+1]-axes[0][k])*scale/seconds)
        a,b,c=vector(i-1,left),vector(i,span),vector(i+1,right)
        error=max(math.dist(a,b),math.dist(b,c))*span
        distance=math.hypot(*b)*span
        accuracy=max(p['hacc'] for p in block)
        speeds=[p.get('speed') for p in block if p.get('speed') is not None]
        # Long recovery requires GPS observations and agreement in both direction and speed.
        stable=error<=min(75,4*accuracy+.18*distance) and all(p.get('provider')=='gps' for p in block)
        if speeds:
            stable=stable and all(abs(speed-math.hypot(*b))<=max(.8,.4*speed) for speed in speeds)
        if span>120:
            stable=stable and len(speeds)>=3 and accuracy<=15
        impossible=len(speeds)>=3 and distance>(max(speeds)*2+3)*span+6*accuracy
        gaps[str(i)]='conflict' if impossible else 'supported' if stable else 'uncertain'
    return gaps


def build_curve(points):
    ps = deduplicate_points(points)
    t = [p['t'] for p in ps]
    lon = []
    for p in ps:
        lon.append(p['lon'] if not lon else lon[-1]+(p['lon']-lon[-1]+180)%360-180)
    axes = [[p['lat'] for p in ps], lon, [p['alt'] for p in ps]]
    # 海拔子曲线：跳过缺失海拔的结点，让插值跨过这些空档。
    known = [(p['t'], p['alt']) for p in ps if p['alt'] is not None and
             p.get('altSource') != 'interpolated-msl']
    alt = _axis([k[0] for k in known], [k[1] for k in known]) if known else None
    if alt:
        alt['maxGapMs'] = MAX_ALTITUDE_GAP_MS
        # A long outage must not change either neighboring segment's end slopes.
        start = 0
        for end in range(1, len(known)+1):
            if end == len(known) or known[end][0]-known[end-1][0] > MAX_ALTITUDE_GAP_MS:
                alt['slopes'][start:end] = slopes(alt['times'][start:end], alt['values'][start:end])
                start = end
    derivatives=[[] for _ in axes]
    start=0
    for end in range(1,len(t)+1):
        if end==len(t) or t[end]-t[end-1]>POSITION_GAP_MS:
            for dest,axis in zip(derivatives,axes):
                dest.extend(slopes(t[start:end],axis[start:end]))
            start=end
    return dict(version=VERSION, gaps=gap_evidence(ps,t,axes), times=t, values=axes, slopes=derivatives, alt=alt)


def altitude_sources(curve, time):
    """Return the MSL observation brackets only when height is actually available."""
    axis = curve.get('alt')
    if _value(axis, time) is None:
        return None
    times = axis['times']
    i = bisect.bisect_left(times, time)
    return (time, time) if times[i] == time else (times[i-1], times[i])


def evaluate(curve, time):
    t = curve['times']
    if not t or time < t[0] or time > t[-1]:
        return None
    i = bisect.bisect_left(t, time)
    if i < len(t) and t[i] == time:
        lat, lon = curve['values'][0][i], curve['values'][1][i]
        return (lat, (lon+180) % 360-180, _value(curve.get('alt'), time))
    a, b = i-1, i
    h = t[b]-t[a]; u = (time-t[a])/h
    result = []
    for axis in (0, 1):
        y, m = curve['values'][axis], curve['slopes'][axis]
        v = (2*u**3-3*u*u+1)*y[a]+(u**3-2*u*u+u)*h*m[a]+(-2*u**3+3*u*u)*y[b]+(u**3-u*u)*h*m[b]
        if h>POSITION_GAP_MS or curve.get('gaps',{}).get(str(a))=='supported':
            v=y[a]+u*(y[b]-y[a])
        result.append((v+180) % 360-180 if axis == 1 else v)
    return (result[0], result[1], _value(curve.get('alt'), time))


def altitude_span(curve):
    """已知海拔的外包范围；内部仍可能有超过 120 秒的不可用缺口。"""
    alt = curve.get('alt')
    if not alt or not alt['times']:
        return None
    return (alt['times'][0], alt['times'][-1])
