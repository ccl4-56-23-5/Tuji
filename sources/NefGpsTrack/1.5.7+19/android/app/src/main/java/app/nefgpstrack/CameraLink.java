package app.nefgpstrack;

import android.content.Context;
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
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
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
    final SnapBridgeFolder folder;
    private final ScheduledExecutorService io=Executors.newSingleThreadScheduledExecutor();
    private final ScheduledExecutorService files=Executors.newSingleThreadScheduledExecutor();
    private final Handler main=new Handler(Looper.getMainLooper());
    private volatile long recording;
    private static final class Closing {
        final long id,ended,since;
        Closing(long route,long stop,long floor){id=route;ended=stop;since=floor;}
    }
    private volatile Closing closing;
    private volatile boolean visible,connected,busy,canSync;
    private final Runnable idle=()->{if(!visible && recording==0)disconnect();};
    private volatile String status="未连接", model="";
    private volatile NikonPtp session;
    private volatile int generation;
    private ScheduledFuture<?> nextScan;
    private CameraLink(Context app){
        this.app=(android.app.Application)app;
        prefs=app.getSharedPreferences("zfc",Context.MODE_PRIVATE);
        folder=new SnapBridgeFolder(app,prefs);
    }

    void visible(boolean value){
        visible=value;
        main.removeCallbacks(idle);
        if(!value && recording==0)main.postDelayed(idle,30000);
    }

    JSONObject state(TrackDb db)throws JSONException{
        int count=0;
        if(recording!=0)try(android.database.Cursor row=db.getReadableDatabase().rawQuery(
                "SELECT COUNT(*) FROM shots WHERE route=?",new String[]{Long.toString(recording)})){
            if(row.moveToFirst())count=row.getInt(0);
        }
        return new JSONObject().put("connected",connected).put("busy",busy).put("canSync",canSync)
                .put("model",model).put("status",status).put("enabled",enabled()).put("count",count)
                .put("folder",prefs.contains(SnapBridgeFolder.TREE)).put("folderName",prefs.getString(SnapBridgeFolder.NAME,""))
                .put("folderStatus",folder.status);
    }

    boolean enabled(){return prefs.getBoolean("enabled",false);}
    void enable(boolean value){
        if(value==enabled())return;
        prefs.edit().putBoolean("enabled",value).putLong("since",System.currentTimeMillis()).apply();
        observe(recording);
    }

    synchronized void observe(long route){
        recording=route;
        if(nextScan!=null){nextScan.cancel(false);nextScan=null;}
        folder.status="";
        if(route==0 && !visible){main.removeCallbacks(idle);main.postDelayed(idle,30000);}
        if(route==0 || !enabled() || !prefs.contains(SnapBridgeFolder.TREE))return;
        long since=prefs.getLong("since",0);
        nextScan=files.scheduleWithFixedDelay(()->{
            try(TrackDb db=new TrackDb(app)){
                folder.scan(db,route,false,since,()->recording==route && enabled() && prefs.getLong("since",0)==since);
            }catch(Exception e){folder.status=e instanceof IOException?e.getMessage():"无法读取照片目录，请重选";}
        },0,5,TimeUnit.SECONDS);
    }

    synchronized void stopAt(long ended){
        if(recording!=0 && enabled()){
            closing=new Closing(recording,ended,prefs.getLong("since",0));
        }
        observe(0);
    }

    void saved(long route){
        Closing last=closing;
        if(last==null || last.id!=route)return;
        String selected=prefs.getString(SnapBridgeFolder.TREE,"");
        if(selected.isEmpty())return;
        // A final bounded pass allows a JPEG still being written at stop to arrive.
        files.schedule(()->{
            try(TrackDb db=new TrackDb(app)){
                new SnapBridgeFolder(app,prefs).scan(db,route,true,
                        Math.max(1,last.since),()->selected.equals(prefs.getString(SnapBridgeFolder.TREE,"")));
            }catch(Exception e){folder.status="末次检查失败，可在路径中补录";}
        },5,TimeUnit.SECONDS);
    }

    void select(android.net.Uri uri){
        folder.choose(uri);
        observe(recording);
    }

    int rescan(long id)throws IOException{
        try(TrackDb db=new TrackDb(app)){
            SnapBridgeFolder manual=new SnapBridgeFolder(app,prefs);
            int n=manual.scan(db,id,true,0,()->!Thread.currentThread().isInterrupted());
            folder.status=manual.status;
            return n;
        }
    }

    // Scope both sockets to Wi-Fi, even when Android keeps cellular as its default network.
    @SuppressWarnings("deprecation")
    private NikonPtp dial()throws IOException{
        ConnectivityManager cm=app.getSystemService(ConnectivityManager.class);
        for(Network net:cm.getAllNetworks()){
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
                    command.setSoTimeout(5000);
                    event.setSoTimeout(5000);
                    command.setTcpNoDelay(true);
                    command.connect(new InetSocketAddress(gateway,15740),4000);
                    String client=prefs.getString("client",null);
                    if(client==null){
                        client=UUID.randomUUID().toString();
                        prefs.edit().putString("client",client).apply();
                    }
                    return new NikonPtp(command,event,UUID.fromString(client));
                }catch(IOException | RuntimeException e){
                    try{command.close();}finally{event.close();}
                    throw new IOException("无法打开相机会话，请连接Z fc热点并关闭其他占用连接的应用",e);
                }
            }
        }
        throw new IOException("未找到相机热点，请在Wi-Fi设置中连接Z fc并保持连接");
    }

    synchronized void connect(){
        if(busy || connected)return;
        int run=++generation;
        busy=true;status="正在连接相机…";
        io.execute(()->{
            try{
                NikonPtp opened=dial();
                synchronized(this){
                    if(run!=generation){opened.close();return;}
                    session=opened;
                }
                String name=opened.open();
                synchronized(this){
                    if(run!=generation)return;
                    model=name;connected=true;busy=false;canSync=opened.canSync();
                    status=canSync?"已连接，等待拍摄":"已连接，机身未开放校时";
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
                    long floor=late?last.since:Math.max(db.activeStarted(),prefs.getLong("since",0));
                    if(shot.receivedMs<floor || (t>0 && t/1000<floor/1000))return;
                    boolean trusted=t>=floor && t<=shot.receivedMs;
                    long at=trusted?t:shot.receivedMs;
                    if(late){
                        if(at>last.ended)return;
                        if(db.active()==last.id && ShutterMarks.record(db.getWritableDatabase(),last.id,at,
                                shot.filename,trusted?"camera":"event",false))return;
                        ShutterMarks.record(db.getWritableDatabase(),last.id,at,shot.filename,trusted?"camera":"event",true);
                    }else if(recording==route && run==generation && enabled()){
                        ShutterMarks.record(db.getWritableDatabase(),route,at,shot.filename,trusted?"camera":"event",false);
                    }
                }catch(RuntimeException e){status="快门标记保存失败，请检查存储空间";}
            });
            if(run==generation)io.schedule(()->poll(run,active),450,TimeUnit.MILLISECONDS);
        }catch(Exception e){failed(run,e);}
    }

    synchronized void sync(){
        if(!connected || !canSync || busy)return;
        int run=generation;
        NikonPtp current=session;
        busy=true;status="正在写入并回读相机时间…";
        io.execute(()->{
            if(run!=generation)return;
            try{
                current.syncClock();
                synchronized(this){
                    if(run==generation){busy=false;status="相机时间已同步，回读通过";}
                }
            }catch(Exception e){failed(run,e);}
        });
    }

    private synchronized void failed(int run,Exception e){
        if(run!=generation)return;
        boolean syncing=connected && busy;
        disconnect();
        String cause=e.getMessage();
        status=(syncing?"校时未确认，请核对机身时间。":"")
                +(cause!=null && cause.matches(".*[一-龥].*")?cause:"相机连接中断，请检查热点并重新连接");
    }

    synchronized void disconnect(){
        generation++;
        NikonPtp old=session;session=null;connected=false;canSync=false;busy=false;
        model="";status="未连接";
        if(old!=null)old.close();
    }
}
