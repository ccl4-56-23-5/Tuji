package app.nefgpstrack;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.SystemClock;
import android.os.Bundle;

public final class TrackService extends Service {
    static final String PREFS = "tracking";
    static final String KEY_ACTIVE = "active";
    static final String KEY_MODE = "mode";
    static final String KEY_ERROR = "error";
    static final String KEY_HEARTBEAT = "serviceHeartbeatUtcMs";
    static final String ACTION_START = "app.nefgpstrack.START";
    static final String ACTION_STOP = "app.nefgpstrack.STOP";
    static final String ACTION_SINGLE = "app.nefgpstrack.SINGLE";
    static final String ACTION_CONFIG = "app.nefgpstrack.CONFIG";
    static final String CHANNEL = "tracking_status";
    private static final String ERROR_CHANNEL = "tracking_errors";
    private static final int NOTIFICATION_ID = 1001;
    private static final int ERROR_NOTIFICATION_ID = 1003;

    private LocationManager manager;
    private HandlerThread locationThread;
    private Handler locationHandler;
    private TrackDb database;
    private volatile boolean foreground;
    private long lastNoticeElapsed;
    static volatile boolean finishing;
    static final String ACTION_RESUME="app.nefgpstrack.RESUME";
    private static volatile TrackService running;
    private static volatile long nextResume;
    private volatile long awaiting,lastWrite;
    private volatile String issue="";
    private ShutterGps captures;
    private final Runnable connectionChange=()->{if(foreground && !finishing)updateNotice(true);};
    private static boolean active(Context app){
        return app.getSharedPreferences(PREFS,MODE_PRIVATE).getBoolean(KEY_ACTIVE,false);
    }
    static String recovery(Context app){
        if(!active(app) || finishing)return "";
        if(app.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)!=PackageManager.PERMISSION_GRANTED)
            return "缺少精确定位权限，允许后可继续本路径";
        TrackService service=running;
        if(service==null||!service.foreground)return "记录尚未恢复，正在重新连接定位服务";
        if(!service.issue.isEmpty())return service.issue;
        if(service.lastWrite<service.awaiting)return "定位服务已启动，等待新的定位点";
        if(SystemClock.elapsedRealtime()-service.lastWrite>75000)return "尚未收到新定位，正在重新请求";
        return "";
    }
    static void resumeIfNeeded(Context app){
        if(!active(app) || finishing || running!=null)return;
        if(app.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)!=PackageManager.PERMISSION_GRANTED)return;
        long now=SystemClock.elapsedRealtime();
        if(now<nextResume)return;
        nextResume=now+10000;
        try{app.startForegroundService(new Intent(app,TrackService.class).setAction(ACTION_RESUME));}
        catch(RuntimeException denied){app.getSharedPreferences(PREFS,MODE_PRIVATE).edit()
                .putString(KEY_ERROR,"系统限制恢复，请检查定位权限和电池限制").apply();}
    }
    private void savedFix(long time){
        if(time>=pendingSince){
            lastWrite=SystemClock.elapsedRealtime();issue="";
            getSharedPreferences(PREFS,MODE_PRIVATE).edit().remove(KEY_ERROR).apply();
            updateNotice(false);
        }
    }
    private volatile long pendingSince;
    private void arm(){
        pendingSince=System.currentTimeMillis();
        awaiting=SystemClock.elapsedRealtime();
    }
    private boolean singleMode;
    private final SingleFixBuffer singleFixBuffer = new SingleFixBuffer();
    private final Runnable singleAltitudeTimeout = () -> {
        if(singleMode&&!finishing&&!singleFixBuffer.isEmpty())finishRecording();
    };
    private final Runnable singleTimeout = () -> { if(singleMode&&!finishing) {
        if(singleFixBuffer.isEmpty())getSharedPreferences(PREFS,MODE_PRIVATE).edit().putString(KEY_ERROR,"单点定位超时，未保存位置。请到开阔处重试。").apply();
        finishRecording();
    } };
    private void finishRecording(){onStartCommand(new Intent(this,TrackService.class).setAction(ACTION_STOP),0,0);}
    private final Runnable retryLocation=()->{
        if(!foreground || finishing || !active(this))return;
        try{arm();configure();}
        catch(RuntimeException problem){issue="请检查系统定位和精确定位权限，稍后自动重试";}
    };
    private final Runnable heartbeat = new Runnable() {
        @Override public void run() {
            if (!foreground) return;
            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                    .putLong(KEY_HEARTBEAT, System.currentTimeMillis()).apply();
            if(!singleMode && !finishing && SystemClock.elapsedRealtime()-Math.max(awaiting,lastWrite)>75000){
                issue="定位中断，正在重新请求GPS";
                new Handler(getMainLooper()).post(retryLocation);
            }
            updateNotice(true);
            locationHandler.postDelayed(this, 15000L);
        }
    };

    private final LocationListener listener = new LocationListener() {
        @Override public void onLocationChanged(Location location) { accept(location); }
        @Override public void onProviderEnabled(String provider) {}
        @Override public void onProviderDisabled(String provider) {}
        @Override public void onStatusChanged(String provider, int status, Bundle extras) {}
    };

    @Override public void onCreate() {
        super.onCreate();
        finishing=false;
        manager = (LocationManager) getSystemService(LOCATION_SERVICE);
        database = new TrackDb(this);
        locationThread = new HandlerThread("track-location");
        locationThread.start();
        locationHandler = new Handler(locationThread.getLooper());
        CameraLink link=CameraLink.get(this);
        captures=new ShutterGps(this,database,locationHandler,new ShutterGps.Sink(){
            public void saved(long time){savedFix(time);}
            public void trouble(String message){issue=message;updateNotice(false);}
        });
        link.trigger=captures;
        link.listen(connectionChange);
        NotificationManager notifications = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        notifications.createNotificationChannel(new NotificationChannel(
                CHANNEL, "轨迹记录状态", NotificationManager.IMPORTANCE_LOW));
        notifications.createNotificationChannel(new NotificationChannel(
                ERROR_CHANNEL, "轨迹记录异常", NotificationManager.IMPORTANCE_DEFAULT));
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_RESUME : intent.getAction();
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        if (ACTION_STOP.equals(action)) {
            if(finishing)return START_NOT_STICKY;
            finishing=true;
            long stoppedAt=System.currentTimeMillis();
            CameraLink.get(this).stopAt(stoppedAt);
            updateNotice(false);
            prefs.edit().putBoolean(KEY_ACTIVE,false).putBoolean("finishing",true).putLong(KEY_HEARTBEAT,0L).apply();
            try{manager.removeUpdates(listener);}catch(SecurityException ignored){}
            captures.finishWhenReady(() -> {
                try {
                    long id=database.active();
                    SingleFixBuffer.Candidate pending=singleFixBuffer.take();
                    if(singleMode&&pending!=null)database.add(pending.fix,pending.altitude);
                    database.finish(stoppedAt);
                    if(singleMode&&id!=0&&database.payload(id).getJSONArray("points").length()==0)database.delete(id);
                } catch(Exception e) { prefs.edit().putString(KEY_ERROR,"路径保存失败："+e.getMessage()).apply(); }
                prefs.edit().putBoolean("finishing",false).apply();
                new Handler(getMainLooper()).post(() -> {stopForeground(STOP_FOREGROUND_REMOVE);foreground=false;stopSelf();});
            });
            return START_NOT_STICKY;
        }
        if(finishing)return START_NOT_STICKY;
        if(ACTION_RESUME.equals(action) && (!active(this)||database.active()==0)){
            prefs.edit().putBoolean(KEY_ACTIVE,false).apply();
            stopSelf();return START_NOT_STICKY;
        }
        if(ACTION_SINGLE.equals(action)&&prefs.getBoolean(KEY_ACTIVE,false))return START_STICKY;
        if (!prefs.getBoolean(KEY_ACTIVE, false) && !ACTION_START.equals(action) && !ACTION_SINGLE.equals(action)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            fail("缺少精确定位权限，请打开应用重新授权");
            return START_NOT_STICKY;
        }
        try {
            singleMode=ACTION_SINGLE.equals(action)||(prefs.getBoolean(KEY_ACTIVE,false)&&prefs.getBoolean("single",false));
            if (!foreground) {
                Notification notice = notification("正在记录真实定位点");
                if (Build.VERSION.SDK_INT >= 29) {
                    startForeground(NOTIFICATION_ID, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
                } else {
                    startForeground(NOTIFICATION_ID, notice);
                }
                foreground = true;
                running=this;nextResume=0;arm();
                database.getWritableDatabase().execSQL("UPDATE shots SET fixState='failed' WHERE fixState='pending'");
                getSystemService(NotificationManager.class).cancel(1002);
                getSystemService(NotificationManager.class).cancel(ERROR_NOTIFICATION_ID);
                locationHandler.post(heartbeat);
            }
            singleMode=ACTION_SINGLE.equals(action)||(prefs.getBoolean(KEY_ACTIVE,false)&&prefs.getBoolean("single",false));
            if(ACTION_CONFIG.equals(action))singleMode=prefs.getBoolean("single",false);
            if(!prefs.getBoolean(KEY_ACTIVE,false))prefs.edit().putBoolean("single",singleMode).putLong("singleStarted",System.currentTimeMillis()).putLong("recordStarted",System.currentTimeMillis()).apply();
            long route=database.begin(singleMode,CameraLink.get(this).enabled());
            CameraLink.get(this).observe(singleMode?0:route);
            if(singleMode){locationHandler.removeCallbacks(singleTimeout);long remaining=120000L-(System.currentTimeMillis()-prefs.getLong("singleStarted",System.currentTimeMillis()));locationHandler.postDelayed(singleTimeout,Math.max(0,remaining));}
            prefs.edit().putBoolean(KEY_ACTIVE, true).putBoolean("finishing",false).remove(KEY_ERROR).apply();
            if(ACTION_CONFIG.equals(action))arm();
            try{configure();}catch(RuntimeException noProvider){issue="定位暂不可用，开启系统定位后将自动重试";}
            locationHandler.post(() -> updateNotice(true));
        } catch (Exception problem) {
            fail("定位服务启动失败：" + problem.getClass().getSimpleName());
            return START_NOT_STICKY;
        }
        return START_STICKY;
    }

    private Notification notification(String text) {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent content = PendingIntent.getActivity(this, 1, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Intent stop = new Intent(this, TrackService.class).setAction(ACTION_STOP);
        PendingIntent stopIntent = PendingIntent.getService(this, 2, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        String title = finishing ? "途记 · 正在保存" : singleMode ? "途记 · 单点定位" : "途记 · 记录沿途";
        Notification notice = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_location)
                .setContentTitle(title)
                .setOnlyAlertOnce(true)
                .setContentText(text)
                .setContentIntent(content)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_media_pause, "停止记录", stopIntent).build())
                .build();
        // 超级岛使用更短的文案：主标题标识状态，主要说明给数量，次要说明给时长。
        return XiaomiIsland.decorate(this, notice, islandTitle(), islandContent(), islandSubContent(),
                finishing, !finishing, islandStopUri());
    }

    /** 岛上显示的主标题，保持短且稳定。 */
    private String islandTitle() {
        return finishing ? "正在保存" : singleMode ? "单点定位" : "记录沿途";
    }

    /** 岛上显示的主要说明。 */
    private String islandContent() {
        if (finishing) return "整理定位点并保存路径";
        if (singleMode) return "等待新鲜卫星定位";
        try {
            return "已记录 " + database.count() + " 点";
        } catch (Exception e) {
            return "正在记录";
        }
    }

    /** 岛上显示的次要说明，缺省不显示。 */
    private String islandSubContent() {
        if (finishing || singleMode) return "";
        long start = getSharedPreferences(PREFS, MODE_PRIVATE).getLong("recordStarted", System.currentTimeMillis());
        long minutes = Math.max(0, (System.currentTimeMillis() - start) / 60000);
        return minutes + " 分钟";
    }

    /**
     * 岛上“停止”按钮的目标 URI。
     * 官方模板库要求 actionIntent 指向的组件在清单里声明 exported="true"，故指向 IslandActionReceiver。
     */
    private String islandStopUri() {
        Intent stop = new Intent(this, IslandActionReceiver.class).setAction(IslandActionReceiver.ACTION_ISLAND_STOP);
        return stop.toUri(Intent.URI_INTENT_SCHEME);
    }

    private void updateNotice(boolean probe) {
        if(!foreground) return;
        if(probe)XiaomiIsland.probe(this,false);
        long now=SystemClock.elapsedRealtime();
        if(!probe&&!finishing&&now-lastNoticeElapsed<10000L)return;
        lastNoticeElapsed=now;
        try {
            long start=getSharedPreferences(PREFS,MODE_PRIVATE).getLong("recordStarted",System.currentTimeMillis());
            long minutes=Math.max(0,(System.currentTimeMillis()-start)/60000);
            String detail=finishing?"整理定位点并保存路径…":singleMode?"等待新鲜卫星定位，成功后自动保存":"已记录"+database.count()+"点 · "+minutes+"分钟";
            long lost=(System.currentTimeMillis()-Math.max(start,database.lastTime()))/60000;
            if(!finishing&&!singleMode&&CameraLink.get(this).enabled())
                detail=CameraLink.get(this).captureNotice()+" · "+database.count()+"个定位点";
            if(!finishing&&!singleMode&&!issue.isEmpty())detail=issue;
            else if(!finishing&&!singleMode&&lost>=3)detail="已"+lost+"分钟未收到新定位 · 请检查定位权限和信号";
            ((NotificationManager)getSystemService(NOTIFICATION_SERVICE)).notify(NOTIFICATION_ID,notification(detail));
        }catch(Exception ignored){/* Denied notification permission must not stop GPS. */}
    }

    private void configure() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            throw new SecurityException("Fine location permission was revoked");
        }
        manager.removeUpdates(listener);
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        if(!singleMode && CameraLink.get(this).enabled()){
            captures.set(database.active());
            return;
        }
        captures.set(0);
        long gpsMs = singleMode ? 1000L : 10000L;
        boolean any = false;
        if (manager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
            // Time matching needs fresh fixes even when the photographer is stationary.
            manager.requestLocationUpdates(LocationManager.GPS_PROVIDER, gpsMs, 0f,
                    listener, locationThread.getLooper());
            any = true;
        }
        if (manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
            manager.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 60000L, 0f,
                    listener, locationThread.getLooper());
            any = true;
        }
        if (!any) throw new IllegalStateException("Location providers disabled");
    }

    private void accept(Location fix) {
        if (finishing || !getSharedPreferences(PREFS,MODE_PRIVATE).getBoolean(KEY_ACTIVE,false) || fix.isFromMockProvider()) return;
        if(!singleMode && CameraLink.get(this).enabled())return;
        long elapsedAge = SystemClock.elapsedRealtimeNanos() - fix.getElapsedRealtimeNanos();
        // Android may deliver genuine fixes late after Doze or as a batch. Preserve
        // their original fix timestamps for photo matching instead of discarding them.
        if (elapsedAge < 0 || elapsedAge > 86_400_000_000_000L || fix.getTime() <= 0L) return;
        if (!fix.hasAccuracy() || !Float.isFinite(fix.getAccuracy()) ||
                fix.getAccuracy() < 0f || fix.getAccuracy() > 100f) return;
        if (!Double.isFinite(fix.getLatitude()) || !Double.isFinite(fix.getLongitude()) ||
                Math.abs(fix.getLatitude()) > 90 || Math.abs(fix.getLongitude()) > 180) return;
        if (fix.hasSpeed() && (!Float.isFinite(fix.getSpeed()) || fix.getSpeed() < 0f)) fix.removeSpeed();
        if (fix.hasBearing() && !Float.isFinite(fix.getBearing())) fix.removeBearing();
        if(singleMode&&(elapsedAge>15_000_000_000L||!LocationManager.GPS_PROVIDER.equals(fix.getProvider())))return;
        AltitudeResolver.Reading altitude = AltitudeResolver.resolve(this, fix);
        if(singleMode){
            boolean first=singleFixBuffer.isEmpty();
            boolean ready=singleFixBuffer.offer(fix,altitude,database.activeStarted());
            if(first&&!singleFixBuffer.isEmpty())locationHandler.postDelayed(singleAltitudeTimeout,SingleFixBuffer.ALTITUDE_WAIT_MS);
            if(ready){
                locationHandler.removeCallbacks(singleTimeout);
                locationHandler.removeCallbacks(singleAltitudeTimeout);
                finishRecording();
            }
            return;
        }
        try {
            boolean added=database.add(fix, altitude);
            if(added)savedFix(fix.getTime());
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().remove(KEY_ERROR).apply();
        } catch (Exception problem) {
            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                    .putString(KEY_ERROR, "保存定位点失败：" + problem.getClass().getSimpleName()).apply();
            return;
        }
    }

    private void fail(String message) {
        CameraLink.get(this).observe(0);
        boolean pending=active(this) && database.active()!=0;
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putBoolean(KEY_ACTIVE, pending).putLong(KEY_HEARTBEAT, 0L)
                .putString(KEY_ERROR, message).apply();
        if (foreground) stopForeground(STOP_FOREGROUND_REMOVE);
        foreground = false;
        try {
            PendingIntent open = PendingIntent.getActivity(this, 4,
                    new Intent(this, MainActivity.class),
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            NotificationManager notifications = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            notifications.notify(ERROR_NOTIFICATION_ID, new Notification.Builder(this, ERROR_CHANNEL)
                    .setSmallIcon(R.drawable.ic_stat_location)
                    .setContentTitle(pending?"途记等待恢复定位":"途记未能启动")
                    .setContentText(message)
                    .setContentIntent(open)
                    .setAutoCancel(true)
                    .build());
        } catch (Exception ignored) { /* Notification permission may be denied. */ }
        stopSelf();
    }

    @Override public void onTaskRemoved(Intent rootIntent) {
        // Keep the user-started foreground service running when the UI task is swiped away.
        super.onTaskRemoved(rootIntent);
    }

    @Override public void onDestroy() {
        if(running==this)running=null;
        foreground=false;
        CameraLink link=CameraLink.get(this);
        link.unlisten(connectionChange);
        if(link.trigger==captures)link.trigger=null;
        link.observe(0);
        try{manager.removeUpdates(listener);}catch(SecurityException ignored){}

        locationHandler.removeCallbacks(heartbeat);
        locationHandler.removeCallbacks(singleTimeout);
        locationHandler.removeCallbacks(singleAltitudeTimeout);
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        if (!prefs.getBoolean(KEY_ACTIVE, false)) {
            prefs.edit().putLong(KEY_HEARTBEAT, 0L).apply();
        }
        locationHandler.post(()->{captures.close();database.close();locationThread.quitSafely();});
        finishing=false;
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
