package app.nefgpstrack;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.function.Predicate;

/** Watch the selected camera hotspot only. Never try an arbitrary default gateway on app start. */
final class WifiReturn {
    private final Context app;
    private final ConnectivityManager manager;
    private final SharedPreferences prefs;
    private final Predicate<Network> onReturn;
    private final Handler main=new Handler(Looper.getMainLooper());
    private ConnectivityManager.NetworkCallback callback;
    private final HashMap<Network,String> identities=new HashMap<>();
    private final HashSet<Network> attempted=new HashSet<>();
    private Network verified;
    private long selectingUntil;

    WifiReturn(Context context,Predicate<Network> onReturn){
        app=context.getApplicationContext();
        manager=app.getSystemService(ConnectivityManager.class);
        prefs=app.getSharedPreferences("zfc",Context.MODE_PRIVATE);
        this.onReturn=onReturn;
    }
    static String identity(String ssid,String bssid){
        if(ssid==null||bssid==null||!bssid.matches("(?i)[0-9a-f]{2}(:[0-9a-f]{2}){5}")
                || "02:00:00:00:00:00".equals(bssid)||"00:00:00:00:00:00".equals(bssid))return "";
        String name=ssid.replaceAll("^\"|\"$","").trim();
        if(name.isEmpty()||WifiManager.UNKNOWN_SSID.equalsIgnoreCase(name))return "";
        return bssid.toLowerCase(Locale.ROOT)+"\n"+name;
    }
    static boolean accepts(String key,String remembered,boolean selecting){
        if(key.isEmpty())return false;
        if(key.equals(remembered))return true;
        return selecting && key.substring(key.indexOf('\n')+1).matches("(?i)(?:NIKON[ _-]*)?Z[ _-]*FC(?:[ _-].*)?");
    }
    void choosing(){
        selectingUntil=SystemClock.elapsedRealtime()+180000;
        attempted.clear();
    }
    void watch(boolean active){
        if(!active){
            if(callback!=null)try{manager.unregisterNetworkCallback(callback);}catch(RuntimeException ignored){}
            callback=null;identities.clear();attempted.clear();verified=null;return;
        }
        if(callback!=null||manager==null)return;
        if(Build.VERSION.SDK_INT>=31){
            callback=new ConnectivityManager.NetworkCallback(ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO){
                @Override public void onCapabilitiesChanged(Network n,NetworkCapabilities caps){
                    if(callback==this && caps.getTransportInfo() instanceof WifiInfo)
                        seen(n,(WifiInfo)caps.getTransportInfo());
                }
                @Override public void onLost(Network n){if(callback==this)lost(n);}
            };
        }else{
            callback=new ConnectivityManager.NetworkCallback(){
                @Override public void onCapabilitiesChanged(Network n,NetworkCapabilities caps){
                    if(callback==this)seen(n,legacy());
                }
                @Override public void onLost(Network n){if(callback==this)lost(n);}
            };
        }
        try{
            manager.registerNetworkCallback(new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(),callback,main);
        }catch(RuntimeException denied){callback=null;}
    }
    @SuppressWarnings("deprecation")
    private WifiInfo legacy(){
        try{return app.getSystemService(WifiManager.class).getConnectionInfo();}
        catch(RuntimeException notAvailable){return null;}
    }
    void lost(Network n){
        identities.remove(n);attempted.remove(n);
        if(n.equals(verified))verified=null;
    }
    private void seen(Network n,WifiInfo info){
        if(info==null)return;
        observe(n,identity(info.getSSID(),info.getBSSID()));
    }
    void observe(Network n,String value){
        if(value.isEmpty())return;
        String old=identities.put(n,value);
        if(n.equals(verified)){
            if(old==null)remember(n);
            return;
        }
        if(!value.equals(old))attempted.remove(n);
        if(!accepts(value,prefs.getString("hotspot",""),SystemClock.elapsedRealtime()<selectingUntil)
                || !attempted.add(n))return;
        // Wait for link properties to arrive. Repeated RSSI/capability updates aren't reconnects.
        main.postDelayed(()->{
            if(value.equals(identities.get(n))&&attempted.contains(n)&&!n.equals(verified))
                onReturn.test(n);
        },650);
    }
    void remember(Network network){
        if(callback==null||network==null)return;
        verified=network;attempted.add(network);selectingUntil=0;
        String key=identities.get(network);
        if(key!=null)prefs.edit().putString("hotspot",key).apply();
    }
}
