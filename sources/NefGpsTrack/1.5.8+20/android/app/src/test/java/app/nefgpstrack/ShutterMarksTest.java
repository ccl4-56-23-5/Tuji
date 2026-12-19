package app.nefgpstrack;

import static org.junit.Assert.*;
import android.content.Context;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.SharedPreferences;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import androidx.exifinterface.media.ExifInterface;
import org.robolectric.shadows.ShadowContentResolver;
import android.database.sqlite.SQLiteDatabase;
import android.location.Location;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.file.Files;
import java.time.Instant;
import java.time.ZoneId;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk={26,34})
public class ShutterMarksTest {
    private Context app;
    private TrackDb db;
    private SQLiteDatabase sql;
    private long route,base;

    @Before public void prepare(){
        app=RuntimeEnvironment.getApplication();
        app.deleteDatabase("track.db");
        db=new TrackDb(app);
        route=db.begin();
        sql=db.getWritableDatabase();
        base=System.currentTimeMillis()-300000;
        sql.execSQL("UPDATE routes SET started=?",new Object[]{base});
    }
    @After public void close(){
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
        assertFalse(ShutterMarks.record(sql,route,base-1,"before.jpg","exif",false));
        assertTrue(ShutterMarks.record(sql,route,base+500,"early.jpg","event",false));
        assertTrue(ShutterMarks.record(sql,route,base+1000,"DSC_1000.NEF","camera",false));
        assertFalse(ShutterMarks.record(sql,route,base+1000,"dsc_1000.JPG","camera",false));
        assertTrue(ShutterMarks.record(sql,route,base+1000,"DSC_1001.JPG","camera",false));
        assertTrue(ShutterMarks.record(sql,route,base+2000,"DSC_1002.JPG","event",false));
        assertTrue(ShutterMarks.record(sql,route,base+81000,"late.jpg","exif",false));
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
        gps(2,102);gps(5,102.0001);
        ShutterMarks.record(sql,route,base+3000,"DSC_0001.JPG","event",false);
        db.finish();
        String old=db.payload(route).getJSONArray("points").toString();
        assertFalse(ShutterMarks.record(sql,route,base+3020,"DSC_0001.JPG","exif",true));
        assertTrue(ShutterMarks.record(sql,route,base+3500,"DSC_0002.JPG","exif",true));
        assertFalse(ShutterMarks.record(sql,route,System.currentTimeMillis()+2000,"after.JPG","exif",true));
        assertFalse(ShutterMarks.record(sql,route,base+3700,"X.JPG","event",false));
        JSONObject saved=db.payload(route);
        assertEquals(old,saved.getJSONArray("points").toString());
        assertEquals("exif",saved.getJSONArray("shots").getJSONObject(0).getString("timeSource"));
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

    @Test public void directoryUsesOriginalTimeAndRecordingZone()throws Exception{
        long start=Instant.parse("2020-01-01T00:00:00Z").toEpochMilli();
        sql.execSQL("UPDATE routes SET started=?,zone='Asia/Shanghai'",new Object[]{start});
        File jpeg=File.createTempFile("tuji",".jpg",app.getCacheDir());
        try(java.io.InputStream in=getClass().getResourceAsStream("/shot.jpg")){
            Files.copy(in,jpeg.toPath(),java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        ExifInterface image=new ExifInterface(jpeg.getPath());
        image.setAttribute(ExifInterface.TAG_MODEL,"NIKON Z fc");
        image.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL,"2020:01:01 08:00:03");
        image.setAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL,"42");
        image.setAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL,null);
        image.saveAttributes();
        SharedPreferences prefs=app.getSharedPreferences("camera-test",Context.MODE_PRIVATE);
        prefs.edit().putString(SnapBridgeFolder.TREE,"content://tuji.camera.test/tree/snap").commit();
        ContentProvider provider=new ContentProvider(){
            public boolean onCreate(){return true;}
            public String getType(Uri u){return "image/jpeg";}
            public int delete(Uri u,String s,String[] a){throw new AssertionError();}
            public int update(Uri u,ContentValues v,String s,String[] a){throw new AssertionError();}
            public Uri insert(Uri u,ContentValues v){throw new AssertionError();}
            public MatrixCursor query(Uri u,String[] columns,String s,String[] a,String o){
                MatrixCursor rows=new MatrixCursor(columns);
                rows.addRow(new Object[]{"dsc","DSC_1234.JPG",System.currentTimeMillis(),jpeg.length()});
                rows.addRow(new Object[]{"vid","VIDEO.MOV",System.currentTimeMillis(),jpeg.length()});
                return rows;
            }
            public ParcelFileDescriptor openFile(Uri u,String mode)throws java.io.FileNotFoundException{
                assertEquals("r",mode);
                return ParcelFileDescriptor.open(jpeg,ParcelFileDescriptor.MODE_READ_ONLY);
            }
        };
        android.content.pm.ProviderInfo info=new android.content.pm.ProviderInfo();
        info.authority="tuji.camera.test";
        provider.attachInfo(app,info);
        ShadowContentResolver.registerProviderInternal(info.authority,provider);
        SnapBridgeFolder folder=new SnapBridgeFolder(app,prefs);
        assertEquals(1,folder.scan(db,route,false,start,()->true));
        assertEquals(start+3420,db.payload(route).getJSONArray("shots").getJSONObject(0).getLong("t"));
        db.finish(start+6000);
        assertEquals(0,folder.scan(db,route,true,0,()->true));
        assertEquals(1,db.list().getJSONObject(0).getInt("shotCount"));
    }

    @Test public void webViewServesTheSceneAsSvg()throws Exception{
        for(String file:new String[]{"coast.svg","chart.svg"}){
            assertEquals("image/svg+xml",MainActivity.assetMime(file));
            try(java.io.InputStream in=app.getAssets().open("ui/"+file)){assertTrue(in.read()>=0);}
        }
        assertEquals("image/png",MainActivity.assetMime("hachi-camera-sticker.png"));
        assertEquals("text/html",MainActivity.assetMime("index.html"));
    }

    @Test public void exifTimeIsStrictAndRespectsOffset(){
        ZoneId z=ZoneId.of("Asia/Shanghai");
        long ref=Instant.parse("2026-12-17T16:01:02.120Z").toEpochMilli();
        assertEquals(ref,SnapBridgeFolder.timestamp("NIKON Z fc","2026:12:18 00:01:02","12",null,z));
        assertEquals(ref,SnapBridgeFolder.timestamp("Z fc","2026:12:17 18:01:02","1200","+02:00",z));
        assertEquals(0,SnapBridgeFolder.timestamp("NIKON Z f","2026:12:18 00:01:02","12",null,z));
        assertEquals(0,SnapBridgeFolder.timestamp("NIKON Z fc","2026:02:30 00:01:02",null,null,z));
        assertEquals(0,SnapBridgeFolder.timestamp("NIKON Z fc","2026:11:01 01:30:00",null,null,ZoneId.of("America/New_York")));
    }
}
