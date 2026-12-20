package app.nefgpstrack;

import android.annotation.SuppressLint;
import android.content.Context;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.SystemClock;
import java.util.ArrayList;
import java.util.Iterator;
import org.json.JSONObject;

/** Owned by TrackService's location looper. Fresh satellite fixes only, not cached last-known points. */
final class ShutterGps implements CameraLink.Trigger,LocationListener {
    static final long INTERVAL=30000, WAIT=20000;
    interface Sink {void saved(long fixTime);void trouble(String message);}
    private final Context app;
    private final TrackDb db;
    private final Handler loop;
    private final LocationManager manager;
    private final Sink sink;
    private final ArrayList<Demand> waiting=new ArrayList<>();
    private long route,scheduled,prewarmUntil,lastUsed;
    private long finishingAt;
    private volatile long active;
    private boolean listening;
    private Location recent;
    // Capture elapsed time at the notification. Wall time can move while the camera reads metadata.
    private final java.util.LinkedHashMap<Long,Long> arrivals=new java.util.LinkedHashMap<>();
    private static final class Demand {
        final long row,received,elapsed;
        Location best;
        Demand(long row,long received,long elapsed){this.row=row;this.received=received;this.elapsed=elapsed;}
    }
    ShutterGps(Context app,TrackDb db,Handler loop,Sink sink){
        this.app=app.getApplicationContext();this.db=db;this.loop=loop;this.sink=sink;
        this.manager=app.getSystemService(LocationManager.class);
    }
    static long next(long origin,long now){return Math.max(0,origin+INTERVAL-now);}
    static boolean qualifies(Location fix,long received,long elapsed,long now){
        return LocationManager.GPS_PROVIDER.equals(fix.getProvider()) && !fix.isFromMockProvider()
            && fix.hasAccuracy() && fix.getAccuracy()>0 && fix.getAccuracy()<=100
            && Math.abs(fix.getLatitude())<=90 && Math.abs(fix.getLongitude())<=180
            && fix.getTime()>=received && fix.getTime()-received<=WAIT
            && fix.getElapsedRealtimeNanos()/1000000L>=elapsed && fix.getElapsedRealtimeNanos()/1000000L<=now;
    }
    void set(long id){
        active=id;
        loop.post(()->{
            if(route==id)return;
            close();
            route=id;
            if(id!=0){scheduled=SystemClock.elapsedRealtime(); tick.run();}
        });
    }
    void finishWhenReady(Runnable save){
        loop.post(new Runnable(){
            @Override public void run(){
                if(finishingAt==0)finishingAt=SystemClock.elapsedRealtime();
                boolean pending=false;
                for(Demand d:waiting)if(d.row!=0){pending=true;break;}
                if(pending && SystemClock.elapsedRealtime()-finishingAt<WAIT){
                    loop.postDelayed(this,200);return;
                }
                active=0;close();save.run();
            }
        });
    }
    // Start the receiver at ObjectAdded, before fetching its metadata. Only confirmed photos create rows.
    @Override public void prepare(long id,long received){
        if(id!=active)return;
        long arrival=SystemClock.elapsedRealtime();
        loop.post(()->{
            if(route!=id || active!=id)return;
            arrivals.entrySet().removeIf(e->arrival-e.getValue()>WAIT);
            arrivals.putIfAbsent(received,arrival);
            if(arrivals.size()>256)arrivals.remove(arrivals.keySet().iterator().next());
            prewarmUntil=arrival+WAIT;
            update();
        });
    }
    // A control-point hint is evidence for an extra track sample only.
    // Do not reset the deadline or create a shot until a file is identified.
    @Override public void extra(long id,long received){
        if(id!=active)return;
        long elapsed=SystemClock.elapsedRealtime();
        loop.post(()->{
            if(route!=id || active!=id || finishingAt!=0)return;
            arrivals.entrySet().removeIf(e->elapsed-e.getValue()>WAIT);
            arrivals.putIfAbsent(received,elapsed);
            if(arrivals.size()>256)arrivals.remove(arrivals.keySet().iterator().next());
            for(Demand d:waiting)if(d.row==0 && elapsed-d.elapsed<250)return;
            waiting.add(new Demand(0,received,elapsed));
            update();
        });
    }
    @Override public void verified(long id,long row,long received){
        loop.post(()->{
            if(route!=id || active!=id){
                ShutterMarks.finish(db.getWritableDatabase(),id,row,"failed",null);return;
            }
            long now=SystemClock.elapsedRealtime();
            long elapsed=arrivals.getOrDefault(received,now-Math.max(0,System.currentTimeMillis()-received));
            scheduled=now+next(elapsed,now);
            prewarmUntil=0;
            waiting.removeIf(r->r.row==0);
            waiting.add(new Demand(row,received,elapsed));
            if(recent!=null)take(recent);
            update();
        });
    }
    private final Runnable tick=new Runnable(){
        @Override public void run(){
            if(route==0 || route!=active)return;
            long now=SystemClock.elapsedRealtime();
            if(finishingAt==0 && now>=scheduled){
                waiting.add(new Demand(0,System.currentTimeMillis(),now));
                scheduled=now+INTERVAL;
            }
            update();
        }
    };
    @SuppressLint("MissingPermission")
    private void update(){
        long now=SystemClock.elapsedRealtime();
        long wake=finishingAt==0?scheduled:now+WAIT;
        for(Iterator<Demand> it=waiting.iterator();it.hasNext();){
            Demand d=it.next();
            if(now>=d.elapsed+WAIT){
                complete(d,d.best,"timeout");it.remove();
            }else wake=Math.min(wake,d.elapsed+WAIT);
        }
        if(prewarmUntil>now)wake=Math.min(wake,prewarmUntil);
        if(!waiting.isEmpty() || prewarmUntil>now){
            if(!listening){
                try{
                    if(!manager.isProviderEnabled(LocationManager.GPS_PROVIDER))throw new IllegalStateException();
                    manager.requestLocationUpdates(LocationManager.GPS_PROVIDER,0L,0f,this,loop.getLooper());
                    listening=true;
                }catch(RuntimeException e){
                    for(Demand d:waiting)complete(d,null,"failed");
                    waiting.clear();prewarmUntil=0;
                    sink.trouble("GPS不可用，请开启精确定位与系统定位");
                }
            }
        }else unbind();
        loop.removeCallbacks(tick);
        if(route!=0 && route==active)loop.postDelayed(tick,Math.max(1,wake-now));
    }
    @Override public void onLocationChanged(Location fix){
        if(route==0 || route!=active)return;
        recent=new Location(fix);
        take(recent);update();
    }
    private void take(Location fix){
        long now=SystemClock.elapsedRealtime();
        for(Iterator<Demand> it=waiting.iterator();it.hasNext();){
            Demand d=it.next();
            if(!qualifies(fix,d.received,d.elapsed,now))continue;
            if(d.best==null || fix.getAccuracy()<d.best.getAccuracy())d.best=fix;
            if(fix.getAccuracy()<=12){
                complete(d,fix,"ok");it.remove();
            }
        }
    }
    private static Object number(double x){return Double.isFinite(x)?x:JSONObject.NULL;}
    static JSONObject sample(Location fix,AltitudeResolver.Reading a)throws org.json.JSONException{
        return new JSONObject().put("t",fix.getTime()).put("lat",fix.getLatitude()).put("lon",fix.getLongitude())
              .put("provider","gps").put("hacc",fix.getAccuracy())
              .put("speed",number(fix.hasSpeed()?fix.getSpeed():Double.NaN))
              .put("bearing",number(fix.hasBearing()?fix.getBearing():Double.NaN))
              .put("alt",number(a.msl)).put("ellipsoidAlt",number(a.ellipsoid))
              .put("altAccuracy",number(a.accuracy)).put("verticalAccuracy",number(a.verticalAccuracy))
              .put("altSource",a.source).put("altProvider",a.provider).put("altHacc",number(a.horizontalAccuracy))
              .put("altLat",a.latitude).put("altLon",a.longitude);
    }
    private void complete(Demand d,Location fix,String reason){
        try{
            if(fix==null){
                if(d.row!=0)ShutterMarks.finish(db.getWritableDatabase(),route,d.row,reason,null);
                if(reason.equals("timeout"))sink.trouble("未获取到新鲜GPS定位，正在等待下一次请求");
                return;
            }
            AltitudeResolver.Reading height=AltitudeResolver.resolve(app,fix);
            if(finishingAt==0 && route==db.active())db.add(fix,height);
            if(d.row!=0){
                String state=lastUsed==fix.getTime()?"shared":"ok";
                ShutterMarks.finish(db.getWritableDatabase(),route,d.row,state,sample(fix,height));
                lastUsed=fix.getTime();
            }
            sink.saved(fix.getTime());
        }catch(Exception failure){
            if(d.row!=0)try{ShutterMarks.finish(db.getWritableDatabase(),route,d.row,"failed",null);}catch(RuntimeException ignored){}
            sink.trouble("保存本次定位失败，请检查存储空间");
        }
    }
    private void unbind(){
        if(listening)try{manager.removeUpdates(this);}catch(RuntimeException ignored){}
        listening=false;
    }
    void close(){
        loop.removeCallbacks(tick);
        unbind();
        for(Demand d:waiting)if(d.row!=0)complete(d,d.best,"failed");
        waiting.clear();arrivals.clear();route=0;prewarmUntil=0;recent=null;lastUsed=0;finishingAt=0;
    }
    @Override public void onProviderDisabled(String provider){sink.trouble("定位已关闭，请开启系统定位");}
    @Override public void onProviderEnabled(String provider){}
    @Override public void onStatusChanged(String provider,int state,Bundle extras){}
}
