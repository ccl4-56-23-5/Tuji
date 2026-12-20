package app.nefgpstrack;

import android.content.Context;
import android.bluetooth.BluetoothDevice;
import android.database.Cursor;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.RouteInfo;
import android.os.Handler;
import android.os.Looper;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.UUID;
import java.util.LinkedHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.time.ZoneId;
import org.json.JSONArray;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.TimeUnit;
import org.json.JSONException;
import org.json.JSONObject;

/** Process-wide session shared by the WebView and foreground recorder. No Activity retained. */
final class CameraLink {
    private static CameraLink instance;
    static synchronized CameraLink get(Context context){
        if(instance==null)instance=new CameraLink(context.getApplicationContext());
        return instance;
    }
    private final android.app.Application app;
    private final SharedPreferences prefs;
    private final SharedPreferences settings;
    private final CopyOnWriteArraySet<Runnable> observers=new CopyOnWriteArraySet<>();
    interface Trigger {
        void prepare(long route,long received);
        default void extra(long route,long received){prepare(route,received);}
        void verified(long route,long row,long received);
    }
    volatile Trigger trigger;
    private ConnectivityManager.NetworkCallback monitor;
    void listen(Runnable task){observers.add(task);}
    void unlisten(Runnable task){observers.remove(task);}
    void changed(){main.post(()->{for(Runnable task:observers)task.run();});}
    String captureNotice(){
        if(connected && btLive)return "蓝牙快门测试 · 30秒保底";
        return connected && session!=null?"快门打点 · 30秒保底":"无快门通知 · 每30秒记录";
    }
    private final ScheduledExecutorService io=Executors.newSingleThreadScheduledExecutor();

    private final Handler main=new Handler(Looper.getMainLooper());
    private volatile long recording;
    private static final class Closing {
        final long id,ended,since;
        Closing(long route,long stop,long floor){id=route;ended=stop;since=floor;}
    }
    private volatile Closing closing;
    private volatile boolean visible,connected,busy,canSync;
    private final Runnable idle=this::closeIdle;
    private synchronized void closeIdle(){
        if(!visible && recording==0){disconnect();wifiReturn.watch(false);bleReturn.watch(false);}
    }
    private volatile String status="未连接", model="";
    private volatile NikonPtp session;
    private volatile int generation;
    private String mode;
    private final BleDiscovery radio;
    private final WifiReturn wifiReturn;
    private final BleReturn bleReturn;
    private Network boundHotspot;
    private NikonBle bluetooth;
    private BluetoothShutter reader;
    private BluetoothDevice paired;
    private long pairedId,readerRoute,hintTime;
    private int readerEpoch,btHints,btShots;
    private volatile boolean btLive;
    private String btPhase="";
    private boolean scanning;
    private int battery=-1;
    private final LinkedHashMap<String,Nearby> nearby=new LinkedHashMap<>();
    private static final class Nearby {
        final BluetoothDevice device;
        final String name;
        int rssi;
        Nearby(BluetoothDevice device,String name,int rssi){
            this.device=device;this.name=name;this.rssi=rssi;
        }
    }
    private static final class ImportTask {
        volatile boolean cancelled;
        volatile int added;
    }
    private volatile ImportTask importing;

    private CameraLink(Context app){
        this.app=(android.app.Application)app;
        prefs=app.getSharedPreferences("zfc",Context.MODE_PRIVATE);
        settings=app.getSharedPreferences(TrackService.PREFS,Context.MODE_PRIVATE);
        migrate(app,settings,prefs);
        radio=new BleDiscovery(app);
        wifiReturn=new WifiReturn(app,this::hotspotReturned);
        bleReturn=new BleReturn(app,this::pairedReturned);
        mode="ble".equals(prefs.getString("mode","wifi"))?"ble":"wifi";
    }

    private void refreshWatchers(){
        main.post(()->{
            synchronized(this){
                if(!visible && recording==0)return;
                wifiReturn.watch(mode.equals("wifi"));
                bleReturn.watch(mode.equals("ble")&&!connected&&!busy&&!scanning);
            }
        });
    }
    void choosingHotspot(){wifiReturn.choosing();}
    private synchronized boolean hotspotReturned(Network net){
        if((!visible&&recording==0)||!mode.equals("wifi")||busy||connected)return false;
        connect(net);
        return true;
    }
    private synchronized void pairedReturned(BluetoothDevice device,String name){
        if((!visible&&recording==0)||!mode.equals("ble")||connected||busy||scanning)return;
        startBle(new Nearby(device,name,0));
    }
    synchronized void visible(boolean value){
        visible=value;
        if(value)refreshWatchers();
        main.removeCallbacks(idle);
        if(!value && recording==0)main.postDelayed(idle,30000);
    }

    JSONObject state(TrackDb db)throws JSONException{
        int count=0;
        if(recording!=0)try(android.database.Cursor row=db.getReadableDatabase().rawQuery(
                "SELECT COUNT(*) FROM shots WHERE route=?",new String[]{Long.toString(recording)})){
            if(row.moveToFirst())count=row.getInt(0);
        }
        synchronized(this){
        JSONArray devices=new JSONArray();
        for(java.util.Map.Entry<String,Nearby> row:nearby.entrySet()){
            Nearby d=row.getValue();
            devices.put(new JSONObject().put("id",row.getKey()).put("name",d.name).put("rssi",d.rssi));
        }
        boolean live=connected && session!=null && mode.equals("wifi");
        return new JSONObject().put("connected",connected).put("busy",busy).put("canSync",canSync)
                .put("btPhase",btPhase).put("btHints",btHints).put("btShots",btShots)
                .put("mode",mode).put("canMark",live || (connected && btLive)).put("battery",battery)
                .put("scanning",scanning).put("devices",devices)
                .put("canImport",live && recording==0 && session.canImport())
                .put("importing",importing!=null).put("importCount",importing==null?0:importing.added)
                .put("model",model).put("status",status).put("enabled",enabled()).put("count",count)
                ;
        }
    }

    synchronized void mode(String value){
        if(!"wifi".equals(value) && !"ble".equals(value))throw new IllegalArgumentException("未知连接方式");
        if(mode.equals(value))return;
        disconnect();
        mode=value;refreshWatchers();
        prefs.edit().putString("mode",value).apply();changed();
    }
    synchronized void scan(){
        if(!"ble".equals(mode) || connected || busy)return;
        disconnect();
        int run=generation;
        scanning=true;status="正在查找附近的尼康相机…";
        radio.start(new BleDiscovery.Listener(){
            @Override public void found(BluetoothDevice target,String label,int rssi){
                synchronized(CameraLink.this){
                    if(run!=generation || !scanning)return;
                    for(Nearby d:nearby.values()){
                        if(d.device.equals(target)){d.rssi=rssi;return;}
                    }
                    if(nearby.size()<32)nearby.put(UUID.randomUUID().toString(),new Nearby(target,label,rssi));
                }
            }
            @Override public void finished(String error){
                synchronized(CameraLink.this){
                    if(run!=generation || !scanning)return;
                    scanning=false;refreshWatchers();changed();
                    status=!error.isEmpty()?error:nearby.isEmpty()?"未找到Z fc，请在机身开始配对后重新扫描":"请选择机身上显示的相机";
                }
            }
        });
    }
    synchronized void bleError(String message){
        if(!mode.equals("ble"))return;
        disconnect();status=message;changed();
    }
    synchronized void bleConnect(String id){
        if(!mode.equals("ble") || connected || busy)return;
        Nearby chosen=nearby.get(id);
        if(chosen==null){status="未找到所选相机，请重新扫描";return;}
        startBle(chosen);
    }
    private void startBle(Nearby chosen){
        disconnect();
        int run=generation;
        busy=true;status="正在连接所选蓝牙相机…";changed();
        main.post(()->{
            NikonBle current;
            synchronized(CameraLink.this){
                if(run!=generation)return;
                bluetooth=current=new NikonBle(app,chosen.device,chosen.name,new NikonBle.Listener(){
                    @Override public void progress(String message){
                        synchronized(CameraLink.this){if(run==generation){status=message;changed();}}
                    }
                    @Override public void ready(boolean clock,int level,String message){
                        synchronized(CameraLink.this){
                            if(run!=generation)return;
                            model="Nikon Z fc";battery=level;status=message;
                            boolean first=!connected;
                            canSync=clock;connected=true;busy=false;
                            if(first){
                                bleReturn.remember(bluetooth.peer(),chosen.name);
                                if(clock)sync();
                            }
                            if(!busy){
                                paired=bluetooth.peer();pairedId=bluetooth.clientIdentity();
                                bluetooth.watchStill();refreshReader();
                            }
                            changed();
                        }
                    }
                    @Override public void hint(long received){
                        synchronized(CameraLink.this){
                            if(run!=generation || reader==null || !enabled() || recording==0)return;
                            if(received-hintTime>=0 && received-hintTime<200)return;
                            hintTime=received;btHints++;
                            Trigger target=trigger;
                            if(target!=null)target.extra(recording,received);
                            reader.wake();changed();
                        }
                    }
                    @Override public void failed(String message){
                        synchronized(CameraLink.this){if(run==generation)bleError(message);}
                    }
                });
            }
            current.start();
        });
    }

    private void stopReader(){
        readerEpoch++;
        BluetoothShutter old=reader;reader=null;readerRoute=hintTime=0;
        btLive=false;btPhase="";
        if(old!=null)old.close();
    }
    // All session transitions are protected by the CameraLink monitor. An old reader
    // cannot add a mark after a reconnect, route change or cadence change.
    private void refreshReader(){
        long id=recording;
        if(paired==null || !connected || !enabled() || id==0){
            stopReader();
            if(paired!=null && connected)btPhase=enabled()?"开始记录后检测快门":"切换快门档可测试";
            return;
        }
        if(reader!=null && id==readerRoute)return;
        stopReader();
        final int epoch=readerEpoch;
        readerRoute=id;btShots=btHints=0;btPhase="正在检测照片通道";
        reader=new BluetoothShutter(paired,pairedId,new BluetoothShutter.Listener(){
            private boolean current(){return readerEpoch==epoch && recording==id && enabled();}
            @Override public void phase(String message){
                synchronized(CameraLink.this){
                    if(!current())return;
                    btLive=false;btPhase=message;changed();
                }
            }
            @Override public void baseline(String source){
                synchronized(CameraLink.this){
                    if(!current())return;
                    btLive=true;btPhase=source+"已接通";changed();
                }
            }
            @Override public void candidate(long received){
                synchronized(CameraLink.this){
                    if(!current())return;
                    Trigger target=trigger;
                    if(target!=null)target.prepare(id,received);
                }
            }
            @Override public void photo(NikonPtp.Shot shot){
                synchronized(CameraLink.this){
                    if(!current() || !btLive)return;
                    long received=arrival(shot.capturedMs,shot.receivedMs,hintTime);
                    if(shot.capturedMs<since() || System.currentTimeMillis()-received>ShutterGps.WAIT)return;
                    try(TrackDb db=new TrackDb(app)){
                        long row=ShutterMarks.bluetooth(db.getWritableDatabase(),id,shot.capturedMs,shot.filename,received);
                        if(row<=0)return;
                        btShots++;
                        Trigger target=trigger;
                        if(target!=null)target.verified(id,row,received);
                        else ShutterMarks.finish(db.getWritableDatabase(),id,row,"failed",null);
                        changed();
                    }catch(RuntimeException err){btPhase="保存快门失败";changed();}
                }
            }
        });
        reader.start();
    }
    static long arrival(long captured,long discovered,long hint){
        return hint>=captured && hint<=discovered && discovered-hint<=3000?hint:discovered;
    }

    static void migrate(Context app,SharedPreferences track,SharedPreferences device){
        if(!track.getBoolean("twoCadences",false)){
            boolean oldCapture=device.getBoolean("enabled",false);
            int old=track.getInt(TrackService.KEY_MODE,1);
            track.edit().putInt(TrackService.KEY_MODE,oldCapture||old==0||old==2?2:1)
                    .putLong("shutterSince",device.getLong("since",0)).putBoolean("twoCadences",true).apply();
        }
        String tree=device.getString("snapTree",null);
        if(tree!=null)try{
            app.getContentResolver().releasePersistableUriPermission(android.net.Uri.parse(tree),
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
        }catch(IllegalArgumentException|SecurityException ignored){}
        device.edit().remove("snapTree").remove("snapName").remove("enabled").remove("since").apply();
    }
    boolean enabled(){return settings.getInt(TrackService.KEY_MODE,1)==2;}
    private long since(){return settings.getLong("shutterSince",0);}
    synchronized void cadence(int code){
        if(code!=1 && code!=2)throw new IllegalArgumentException("请选择10秒或快门打点");
        if(settings.getInt(TrackService.KEY_MODE,1)==code)return;
        if(code==2 && recording!=0)try(TrackDb db=new TrackDb(app)){db.markShutter(recording);}
        settings.edit().putInt(TrackService.KEY_MODE,code).putLong("shutterSince",System.currentTimeMillis()).apply();
        refreshReader();
        changed();
    }
    synchronized void observe(long route){
        if(route!=0)cancelImport();
        recording=route;refreshReader();
        if(route!=0)refreshWatchers();
        if(route==0 && !visible){main.removeCallbacks(idle);main.postDelayed(idle,30000);}
    }
    synchronized void stopAt(long ended){
        if(recording!=0 && enabled())closing=new Closing(recording,ended,since());
        observe(0);
    }
    synchronized void cancelImport(){
        if(importing!=null)importing.cancelled=true;
    }

    // Called only on the import executor. All PTP commands share the live polling worker.
    JSONObject importPhotos(long id)throws IOException,JSONException{
        ImportTask job=new ImportTask();
        final int run;
        final NikonPtp ptp;
        synchronized(this){
            if(recording!=0)throw new IOException("请先结束当前记录");
            if(!connected || session==null || !session.canImport() || busy)
                throw new IOException("请先连接可读取照片清单的Wi-Fi相机");
            ptp=session;run=generation;importing=job;busy=true;status="正在读取照片信息…";
        }
        boolean complete=false;
        try{
            Future<?> result=io.submit(()->{
                try(TrackDb db=new TrackDb(app)){
                    long start,end;
                    ZoneId zone;
                    try(Cursor row=db.getReadableDatabase().rawQuery(
                            "SELECT started,ended,zone FROM routes WHERE id=? AND kind='track' AND state='saved'",
                            new String[]{Long.toString(id)})){
                        if(!row.moveToFirst() || row.isNull(1))throw new IOException("请选择已保存的连续路径");
                        start=row.getLong(0);end=row.getLong(1);
                        zone=row.isNull(2)?ZoneId.systemDefault():ZoneId.of(row.getString(2));
                    }
                    if(db.active()!=0)throw new IOException("请先完成当前记录");
                    try{
                        ptp.importPhotos(start,end,zone,()->run==generation && !job.cancelled && recording==0,
                                shot->{
                                    if(!job.cancelled && run==generation && ShutterMarks.record(db.getWritableDatabase(),
                                            id,shot.capturedMs,shot.filename,"camera",true))job.added++;
                                });
                    }catch(IOException e){
                        if(!job.cancelled){failed(run,e);throw e;}
                    }
                    return null;
                }
            });
            result.get();
            complete=true;
            return new JSONObject().put("added",job.added).put("cancelled",job.cancelled);
        }catch(InterruptedException e){
            job.cancelled=true;Thread.currentThread().interrupt();
            throw new IOException("补录已中断",e);
        }catch(ExecutionException e){
            if(e.getCause() instanceof IOException)throw (IOException)e.getCause();
            throw new IOException("补录失败，已保存的标记会保留",e);
        }finally{
            synchronized(this){
                if(importing==job){
                    importing=null;busy=false;
                    status=(job.cancelled?"已取消":complete?"补录完成":"未完成补录")+"，新增"+job.added+"张";
                }
            }
        }
    }

    // Scope both sockets to Wi-Fi, even when Android keeps cellular as its default network.
    @SuppressWarnings("deprecation")
    private NikonPtp dial(int run,Network selected)throws IOException{
        ConnectivityManager cm=app.getSystemService(ConnectivityManager.class);
        for(Network net:cm.getAllNetworks()){
            if(selected!=null&&!net.equals(selected))continue;
            NetworkCapabilities caps=cm.getNetworkCapabilities(net);
            LinkProperties link=cm.getLinkProperties(net);
            if(caps==null || link==null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN))continue;
            for(RouteInfo route:link.getRoutes()){
                InetAddress gateway=route.getGateway();
                if(!route.isDefaultRoute() || !(gateway instanceof Inet4Address) || !gateway.isSiteLocalAddress())continue;
                Socket command=new Socket(),event=new Socket();
                try{
                    net.bindSocket(command);
                    net.bindSocket(event);
                    command.setSoTimeout(4000);
                    event.setSoTimeout(4000);
                    command.setTcpNoDelay(true);
                    command.connect(new InetSocketAddress(gateway,15740),4000);
                    String client=prefs.getString("client",null);
                    if(client==null){
                        client=UUID.randomUUID().toString();
                        prefs.edit().putString("client",client).apply();
                    }
                    watchWifi(cm,net,gateway,run);
                    return new NikonPtp(command,event,UUID.fromString(client));
                }catch(IOException | RuntimeException e){
                    try{command.close();}finally{event.close();}
                    throw new IOException("无法打开相机会话，请连接Z fc热点并关闭其他占用连接的应用",e);
                }
            }
        }
        throw new IOException("未找到相机热点，请在Wi-Fi设置中连接Z fc并保持连接");
    }

    private synchronized void watchWifi(ConnectivityManager cm,Network bound,InetAddress gateway,int run)throws IOException{
        if(run!=generation)throw new IOException("连接已取消");
        boundHotspot=bound;
        monitor=new ConnectivityManager.NetworkCallback(){
            @Override public void onLost(Network lost){
                if(bound.equals(lost))failed(run,new IOException("相机热点已断开，请重新连接"));
            }
            @Override public void onLinkPropertiesChanged(Network net,LinkProperties props){
                if(!bound.equals(net))return;
                for(RouteInfo r:props.getRoutes())if(r.isDefaultRoute() && gateway.equals(r.getGateway()))return;
                failed(run,new IOException("已离开相机热点，请重新连接"));
            }
        };
        cm.registerNetworkCallback(new android.net.NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(),monitor,main);
    }
    synchronized void connect(){connect(null);}
    private synchronized void connect(Network selected){
        if(!mode.equals("wifi") || busy || connected)return;
        int run=++generation;
        busy=true;status="正在连接相机…";changed();
        io.execute(()->{
            try{
                NikonPtp opened=dial(run,selected);
                synchronized(this){
                    if(run!=generation){opened.close();return;}
                    session=opened;
                }
                String name=opened.open();
                synchronized(this){
                    if(run!=generation)return;
                    model=name;connected=true;busy=false;canSync=opened.canSync();
                    Network confirmed=boundHotspot;
                    main.post(()->{if(run==generation)wifiReturn.remember(confirmed);});
                    status=canSync?"已连接，等待拍摄":"已连接，机身未开放校时";
                    opened.onCandidate(received->{
                        Trigger listener=trigger;
                        long route=recording;
                        if(run==generation && listener!=null && route!=0 && enabled() && received>=since())
                            listener.prepare(route,received);
                    });
                    if(canSync)sync();
                    changed();
                }
                poll(run,opened);
            }catch(Exception e){failed(run,e);}
        });
    }

    private void poll(int run,NikonPtp active){
        if(run!=generation)return;
        try{
            active.poll(shot->{
                if(run!=generation)return;
                Closing last=closing;
                long t=shot.capturedMs, route=recording;
                long when=t>0 && t<=shot.receivedMs?t:shot.receivedMs;
                boolean late=last!=null && shot.receivedMs<=last.ended+15000 && when<=last.ended;
                if(!late && (route==0 || !enabled()))return;
                try(TrackDb db=new TrackDb(app)){
                    long floor=late?last.since:Math.max(db.activeStarted(),since());
                    if(shot.receivedMs<floor || (t>0 && t/1000<floor/1000))return;
                    boolean trusted=t>=floor && t<=shot.receivedMs;
                    long at=trusted?t:shot.receivedMs;
                    if(late){
                        if(at>last.ended)return;
                        if(db.active()==last.id && ShutterMarks.record(db.getWritableDatabase(),last.id,at,
                                shot.filename,trusted?"camera":"event",false))return;
                        ShutterMarks.record(db.getWritableDatabase(),last.id,at,shot.filename,trusted?"camera":"event",true);
                    }else if(recording==route && run==generation && enabled()){
                        long row=ShutterMarks.live(db.getWritableDatabase(),route,at,shot.filename,
                                trusted?"camera":"event",shot.receivedMs);
                        if(row>0){
                            Trigger listener=trigger;
                            if(listener!=null)listener.verified(route,row,shot.receivedMs);
                            else ShutterMarks.finish(db.getWritableDatabase(),route,row,"failed",null);
                            changed();
                        }
                    }
                }catch(RuntimeException e){status="快门标记保存失败，请检查存储空间";}
            });
            if(run==generation)io.schedule(()->poll(run,active),recording!=0 && enabled()?150:450,TimeUnit.MILLISECONDS);
        }catch(Exception e){failed(run,e);}
    }

    synchronized void sync(){
        if(!connected || !canSync || busy)return;
        int run=generation;
        if(bluetooth!=null){
            NikonBle peer=bluetooth;
            busy=true;status="正在通过蓝牙发送校时请求…";
            main.post(()->{if(run==generation)peer.sync();});
            return;
        }
        NikonPtp current=session;
        busy=true;status="正在写入并回读相机时间…";
        io.execute(()->{
            if(run!=generation)return;
            try{
                current.syncClock();
                synchronized(this){
                    if(run==generation){busy=false;status="相机时间已同步，回读通过";changed();}
                }
            }catch(NikonPtp.ClockRejected e){
                synchronized(this){
                    if(run==generation){busy=false;status="校时未确认，仍可接收成片，请核对机身时间";changed();}
                }
            }catch(Exception e){failed(run,e);}
        });
    }

    private synchronized void failed(int run,Exception e){
        if(run!=generation)return;
        boolean syncing=connected && busy && importing==null;
        disconnect();
        String cause=e.getMessage();
        status=(syncing?"校时未确认，请核对机身时间。":"")
                +(cause!=null && cause.matches(".*[一-龥].*")?cause:"相机连接中断，请检查热点并重新连接");changed();
    }

    synchronized void disconnect(){
        generation++;
        paired=null;pairedId=0;stopReader();btShots=btHints=0;
        boundHotspot=null;
        refreshWatchers();
        if(monitor!=null){
            try{app.getSystemService(ConnectivityManager.class).unregisterNetworkCallback(monitor);}
            catch(IllegalArgumentException|SecurityException ignored){}
            monitor=null;
        }
        if(importing!=null){importing.cancelled=true;importing=null;}
        radio.stop();scanning=false;nearby.clear();battery=-1;
        NikonBle prior=bluetooth;bluetooth=null;
        if(prior!=null)main.post(prior::close);
        NikonPtp old=session;session=null;connected=false;canSync=false;busy=false;
        model="";status="未连接";
        if(old!=null)old.close();
        changed();
    }
}
