package app.nefgpstrack;

import static org.junit.Assert.*;
import android.content.Context;
import android.database.sqlite.SQLiteDatabase;
import android.location.Location;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.file.Files;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

@RunWith(RobolectricTestRunner.class)
@Config(sdk={26,34})
public class ShutterMarksTest {
    private Context app;
    private TrackDb db;
    private SQLiteDatabase sql;
    private long route,base;

    @Before public void prepare(){
        // Each Robolectric test owns a new Application and preference store.
        ReflectionHelpers.setStaticField(CameraLink.class, "instance", null);
        app=RuntimeEnvironment.getApplication();
        app.deleteDatabase("track.db");
        db=new TrackDb(app);
        route=db.begin();
        sql=db.getWritableDatabase();
        base=System.currentTimeMillis()-300000;
        sql.execSQL("UPDATE routes SET started=?",new Object[]{base});
    }
    @After public void close(){
        ReflectionHelpers.setStaticField(CameraLink.class, "instance", null);
        db.close();app.deleteDatabase("track.db");
    }

    private void gps(int seconds,double lon){
        Location p=new Location("gps");
        p.setTime(base+seconds*1000L);p.setLongitude(lon);p.setLatitude(20);
        p.setAccuracy(4f);
        assertTrue(db.add(p,AltitudeResolver.resolve(app,p)));
    }

    @Test public void burstDualFormatAndGaps()throws Exception{
        gps(1,179.99);gps(3,-179.99);gps(200,-179.98);
        assertFalse(ShutterMarks.record(sql,route,base-1,"before.jpg","camera",false));
        assertTrue(ShutterMarks.record(sql,route,base+500,"early.jpg","event",false));
        assertTrue(ShutterMarks.record(sql,route,base+1000,"DSC_1000.NEF","camera",false));
        assertFalse(ShutterMarks.record(sql,route,base+1000,"dsc_1000.JPG","camera",false));
        assertTrue(ShutterMarks.record(sql,route,base+1000,"DSC_1001.JPG","camera",false));
        assertTrue(ShutterMarks.record(sql,route,base+2000,"DSC_1002.JPG","event",false));
        assertTrue(ShutterMarks.record(sql,route,base+81000,"late.jpg","camera",false));
        JSONObject live=db.payload(route);
        JSONArray marks=live.getJSONArray("shots");
        assertEquals(5,marks.length());
        assertEquals(3,live.getJSONArray("rawPoints").length());
        assertEquals("unknown",marks.getJSONObject(0).getString("position"));
        assertEquals("sample",marks.getJSONObject(1).getString("position"));
        assertEquals("estimated",marks.getJSONObject(3).getString("position"));
        assertEquals(180,Math.abs(marks.getJSONObject(3).getDouble("lon")),1e-6);
        assertFalse(marks.getJSONObject(4).has("lat"));
        assertEquals(5,db.list().getJSONObject(0).getInt("shotCount"));
    }

    @Test public void delayedPhotosOverlaySavedTrackAndExport()throws Exception{
        db.markShutter(route);
        gps(2,102);gps(5,102.0001);
        ShutterMarks.record(sql,route,base+3000,"DSC_0001.JPG","event",false);
        db.finish();
        String old=db.payload(route).getJSONArray("points").toString();
        assertFalse(ShutterMarks.record(sql,route,base+3020,"DSC_0001.JPG","camera",true));
        assertTrue(ShutterMarks.record(sql,route,base+3500,"DSC_0002.JPG","camera",true));
        assertFalse(ShutterMarks.record(sql,route,System.currentTimeMillis()+2000,"after.JPG","camera",true));
        assertFalse(ShutterMarks.record(sql,route,base+3700,"X.JPG","event",false));
        JSONObject saved=db.payload(route);
        assertEquals(old,saved.getJSONArray("points").toString());
        assertEquals("camera",saved.getJSONArray("shots").getJSONObject(0).getString("timeSource"));
        assertEquals(2,saved.getJSONArray("shots").length());
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        assertEquals(2,TrackExport.write(app,out,route,"tuji-cross-platform-fixture"));
        File dir=new File("build/test-output");
        assertTrue(dir.mkdirs()||dir.isDirectory());
        Files.write(new File(dir,"synthetic-shots.clp").toPath(),out.toByteArray());
        db.delete(route);
        try(android.database.Cursor c=sql.rawQuery("SELECT COUNT(*) FROM shots",null)){
            assertTrue(c.moveToFirst());assertEquals(0,c.getInt(0));
        }
    }

    @Test public void upgradeV4PreservesSavedAndSinglePoint()throws Exception{
        gps(1,117);
        db.finish();
        String before=db.payload(route).toString();
        sql.execSQL("DROP TABLE shots");
        sql.execSQL("CREATE TABLE legacy AS SELECT id,started,ended,state,kind,payload FROM routes");
        sql.execSQL("DROP TABLE routes");sql.execSQL("CREATE TABLE routes(id INTEGER PRIMARY KEY AUTOINCREMENT,started INTEGER NOT NULL,ended INTEGER,state TEXT NOT NULL,kind TEXT NOT NULL DEFAULT 'track',payload TEXT)");
        sql.execSQL("INSERT INTO routes SELECT * FROM legacy");sql.execSQL("DROP TABLE legacy");
        sql.setVersion(4);
        db.close();db=new TrackDb(app);
        assertEquals(before,db.payload(route).toString());
        assertEquals(0,db.list().getJSONObject(0).getInt("shotCount"));
        long single=db.begin(true);
        assertFalse(ShutterMarks.record(db.getWritableDatabase(),single,System.currentTimeMillis()+1,"A.JPG","event",false));
    }

    @Test public void webViewServesTheSceneAsSvg()throws Exception{
        for(String file:new String[]{"coast.svg","chart.svg"}){
            assertEquals("image/svg+xml",MainActivity.assetMime(file));
            try(java.io.InputStream in=app.getAssets().open("ui/"+file)){assertTrue(in.read()>=0);}
        }
        assertEquals("image/png",MainActivity.assetMime("hachi-camera-sticker.png"));
        assertEquals("text/html",MainActivity.assetMime("index.html"));
    }


    @Test public void modeSurvivesWithoutPhotosAndModeSwitch()throws Exception{
        assertFalse(db.payload(route).optBoolean("shutterMode"));
        db.begin(false,true);db.begin(false,false);db.finish();
        assertTrue(db.list().getJSONObject(0).getBoolean("shutterMode"));
        assertEquals(0,db.list().getJSONObject(0).getInt("shotCount"));
        assertTrue(db.payload(route).getBoolean("shutterMode"));
        assertFalse(db.payload(db.begin(true,true)).optBoolean("shutterMode"));
    }
    @Test public void gpsMustBeFreshAndThirtySecondsResets(){
        Location fix=new Location("gps");
        fix.setElapsedRealtimeNanos(2000_000_000L);
        fix.setTime(2000);fix.setAccuracy(4);
        assertFalse(ShutterGps.qualifies(fix,2100,1999,2200));
        assertFalse(ShutterGps.qualifies(fix,1999,2001,2200));
        assertTrue(ShutterGps.qualifies(fix,1900,1900,2200));
        fix.setAccuracy(101);assertFalse(ShutterGps.qualifies(fix,1900,1900,2200));
        assertEquals(30000,ShutterGps.next(1000,1000));
        assertEquals(1000,ShutterGps.next(1000,30000));
        assertEquals(29000,ShutterGps.next(29000,30000));
        assertEquals(0,ShutterGps.next(1000,31000));
    }
    @Test public void realFixRoundTripAndMissedExposure()throws Exception{
        db.markShutter(route);
        gps(2,102);gps(6,102.0001);
        long t=base+3000;
        long row=ShutterMarks.live(sql,route,t,"DSC_0001.NEF","camera",t+100);
        long burst=ShutterMarks.live(sql,route,t,"DSC_0002.NEF","camera",t+101);
        long timed=ShutterMarks.live(sql,route,t+1000,"DSC_0003.JPG","event",t+1000);
        assertEquals(3,db.list().getJSONObject(0).getInt("pendingShots"));
        Location fix=new Location("gps");
        fix.setTime(t+500);fix.setLatitude(20);fix.setLongitude(102.00005);fix.setAccuracy(6);
        androidx.core.location.LocationCompat.setMslAltitudeMeters(fix,123.0);
        androidx.core.location.LocationCompat.setMslAltitudeAccuracyMeters(fix,4f);
        JSONObject point=ShutterGps.sample(fix,AltitudeResolver.resolve(app,fix));
        assertTrue(ShutterMarks.finish(sql,route,row,"ok",point));
        assertTrue(ShutterMarks.finish(sql,route,burst,"shared",point));
        db.finish();
        assertThrows(IllegalStateException.class,()->TrackExport.write(app,new ByteArrayOutputStream(),route,"test"));
        assertTrue(ShutterMarks.finish(sql,route,timed,"timeout",null));
        assertFalse(ShutterMarks.finish(sql,route,timed,"ok",point));
        JSONArray shots=db.payload(route).getJSONArray("shots");
        assertEquals("fix",shots.getJSONObject(0).getString("position"));
        assertEquals(t+500,shots.getJSONObject(0).getJSONObject("fix").getLong("t"));
        assertEquals(t+100,shots.getJSONObject(0).getLong("receivedMs"));
        assertEquals("unknown",shots.getJSONObject(2).getString("position"));
        assertFalse(shots.getJSONObject(2).has("lat"));
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        TrackExport.write(app,out,route,"tuji-cross-platform-fixture");
        File dir=new File("build/test-output");assertTrue(dir.mkdirs() || dir.isDirectory());
        Files.write(new File(dir,"synthetic-fix.clp").toPath(),out.toByteArray());
    }
    @Test public void bluetoothExportForDesktop()throws Exception{
        db.markShutter(route);gps(2,102);gps(6,102.0001);
        long t=base+3000;
        Location fix=new Location("gps");
        fix.setTime(t+500);fix.setLatitude(20);fix.setLongitude(102.00005);fix.setAccuracy(5);
        androidx.core.location.LocationCompat.setMslAltitudeMeters(fix,123.0);
        androidx.core.location.LocationCompat.setMslAltitudeAccuracyMeters(fix,4f);
        JSONObject point=ShutterGps.sample(fix,AltitudeResolver.resolve(app,fix));
        long first=ShutterMarks.bluetooth(sql,route,t,"DSC_0010.NEF",t+100);
        assertTrue(ShutterMarks.bluetooth(sql,route,t,"DSC_0010.JPG",t+100)<0);
        long second=ShutterMarks.bluetooth(sql,route,t,"DSC_0011.NEF",t+100);
        assertTrue(ShutterMarks.finish(sql,route,first,"ok",point));
        assertTrue(ShutterMarks.finish(sql,route,second,"shared",point));
        db.finish();
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        TrackExport.write(app,out,route,"tuji-cross-platform-fixture");
        File dir=new File("build/test-output");assertTrue(dir.mkdirs() || dir.isDirectory());
        Files.write(new File(dir,"synthetic-ble.clp").toPath(),out.toByteArray());
    }
    @Test public void cadenceMigrationAndIndependentRadio()throws Exception{
        android.content.SharedPreferences settings=app.getSharedPreferences(TrackService.PREFS,0);
        android.content.SharedPreferences z=app.getSharedPreferences("zfc",0);
        settings.edit().clear().putInt("mode",0).apply();z.edit().clear().apply();
        CameraLink.migrate(app,settings,z);assertEquals(2,settings.getInt("mode",-1));
        settings.edit().clear().putInt("mode",1).apply();z.edit().putBoolean("enabled",true).apply();
        CameraLink.migrate(app,settings,z);assertEquals(2,settings.getInt("mode",-1));
        assertFalse(z.contains("enabled"));
        CameraLink c=CameraLink.get(app);c.observe(route);c.cadence(1);c.mode("ble");
        assertFalse(c.enabled());assertEquals("ble",c.state(db).getString("mode"));
        c.cadence(2);c.mode("wifi");assertTrue(c.enabled());
        assertTrue(db.payload(route).getBoolean("shutterMode"));assertEquals(route,db.active());
        assertThrows(IllegalArgumentException.class,()->c.cadence(0));
        c.observe(0);c.cadence(1);
    }
    @Test public void staleActiveFlagRequiresServiceAndFreshFix(){
        android.content.SharedPreferences s=app.getSharedPreferences(TrackService.PREFS,0);
        s.edit().putBoolean("active",true).putLong(TrackService.KEY_HEARTBEAT,System.currentTimeMillis()).apply();
        assertFalse(TrackService.recovery(app).isEmpty());
        s.edit().putBoolean("active",false).apply();
        assertTrue(TrackService.recovery(app).isEmpty());
    }
}
