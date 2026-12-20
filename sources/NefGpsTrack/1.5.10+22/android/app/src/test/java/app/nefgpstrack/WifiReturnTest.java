package app.nefgpstrack;

import org.junit.Test;
import static org.junit.Assert.*;

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner.class)
@org.robolectric.annotation.Config(sdk={26,34})
@org.robolectric.annotation.LooperMode(org.robolectric.annotation.LooperMode.Mode.PAUSED)
public class WifiReturnTest {
    private void awaitCallbacks(){
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(1,java.util.concurrent.TimeUnit.SECONDS);
    }
    @Test public void reconnectOncePerNetworkAndCancelLostNetwork(){
        android.content.Context app=org.robolectric.RuntimeEnvironment.getApplication();
        String key=WifiReturn.identity("Z fc_1234567","da:ab:00:11:22:34");
        android.net.Network n=org.robolectric.shadows.ShadowNetwork.newInstance(27);
        java.util.ArrayList<android.net.Network> attempts=new java.util.ArrayList<>();
        WifiReturn watcher=new WifiReturn(app,attempts::add);
        watcher.watch(true);
        watcher.choosing();
        watcher.observe(n,key);watcher.lost(n);awaitCallbacks();
        assertTrue(attempts.isEmpty());
        watcher.observe(n,key);watcher.observe(n,key);awaitCallbacks();
        assertEquals(1,attempts.size());
        watcher.remember(n);
        watcher.observe(n,key);awaitCallbacks();
        assertEquals(1,attempts.size());
        watcher.lost(n);watcher.observe(n,key);awaitCallbacks();
        assertEquals(2,attempts.size());
        watcher.lost(n);watcher.observe(n,key);watcher.watch(false);awaitCallbacks();
        assertEquals(2,attempts.size());
    }
    @Test public void rememberedHotspotRequiresBothIdentifiers(){
        String id=WifiReturn.identity("\"Z fc_1234567\"","DA:AB:00:11:22:33");
        assertTrue(WifiReturn.accepts(WifiReturn.identity("Z fc_1234567","da:ab:00:11:22:33"),id,false));
        assertFalse(WifiReturn.accepts(WifiReturn.identity("Z fc_1234567","da:ab:00:11:22:34"),id,false));
        assertFalse(WifiReturn.accepts(WifiReturn.identity("Home","da:ab:00:11:22:33"),id,false));
        assertFalse(WifiReturn.accepts("","",true));
        assertEquals("",WifiReturn.identity("Z fc_1234567","02:00:00:00:00:00"));
        assertEquals("",WifiReturn.identity("<unknown ssid>","da:ab:00:11:22:33"));
    }
    @Test public void newHotspotOnlyDuringExplicitCameraSelection(){
        String key=WifiReturn.identity("Nikon_Zfc_1234567","da:ab:00:11:22:34");
        assertFalse(WifiReturn.accepts(key,"",false));
        assertTrue(WifiReturn.accepts(key,"",true));
        assertFalse(WifiReturn.accepts(WifiReturn.identity("guest","da:ab:00:11:22:34"),"",true));
    }
}
