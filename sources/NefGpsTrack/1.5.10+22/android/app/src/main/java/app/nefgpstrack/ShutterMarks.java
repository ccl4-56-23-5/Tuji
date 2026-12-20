package app.nefgpstrack;

import android.content.ContentValues;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Camera timestamps are a separate event stream. Never insert synthetic GPS observations. */
final class ShutterMarks {
    static void create(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE shots(route INTEGER NOT NULL,t INTEGER NOT NULL,name TEXT NOT NULL,"
                + "source TEXT NOT NULL,clock TEXT NOT NULL,received INTEGER,fixState TEXT,fix TEXT,PRIMARY KEY(route,name,t))");
        db.execSQL("CREATE INDEX shots_time ON shots(route,t)");
    }

    static String stem(String file) {
        String name=file.substring(Math.max(file.lastIndexOf('/'),file.lastIndexOf('\\'))+1);
        int end=name.lastIndexOf('.');
        name=(end>0?name.substring(0,end):name).trim().toUpperCase(Locale.ROOT);
        return name.length()>128?"":name;
    }

    static boolean record(SQLiteDatabase db,long route,long t,String file,String clock,boolean saved) {
        return insert(db,route,t,file,clock,saved,0,"wifi")>0;
    }
    static long live(SQLiteDatabase db,long route,long t,String file,String clock,long received){
        return insert(db,route,t,file,clock,false,received,"wifi");
    }
    static long bluetooth(SQLiteDatabase db,long route,long t,String file,long received){
        if(t<=0 || received<t || received-t>5000)return -1;
        return insert(db,route,t,file,"camera",false,received,"ble");
    }
    private static long insert(SQLiteDatabase db,long route,long t,String file,String clock,boolean saved,long received,String source){
        String name=stem(file);
        if(route<=0 || t<=0 || name.isEmpty())return -1;
        db.beginTransactionNonExclusive();
        try {
            String[] id={Long.toString(route)};
            try(Cursor r=db.rawQuery("SELECT started,ended,state,kind FROM routes WHERE id=?",id)){
                if(!r.moveToFirst() || !"track".equals(r.getString(3))
                        || !(saved?"saved":"recording").equals(r.getString(2))
                        || t<r.getLong(0) || (!r.isNull(1) && t>r.getLong(1)))return -1;
            }
            // A burst can produce multiple different file numbers in the very same second.
            String[] near={id[0],name,Long.toString(t-3000),Long.toString(t+3000)};
            ContentValues v=new ContentValues();
            v.put("route",route);v.put("t",t);v.put("name",name);
            v.put("source",source);v.put("clock",clock);
            if(received>0){v.put("received",received);v.put("fixState","pending");}
            long match=-1;
            try(Cursor c=db.rawQuery("SELECT rowid,clock FROM shots WHERE route=? AND name=? AND t BETWEEN ? AND ? LIMIT 1",near)){
                if(c.moveToFirst()){
                    if(!"camera".equals(clock) || !"event".equals(c.getString(1)))return -1;
                    match=c.getLong(0);
                }
            }
            long result=-1;
            if(match<0)result=db.insertOrThrow("shots",null,v);
            else db.update("shots",v,"rowid=?",new String[]{Long.toString(match)});
            db.setTransactionSuccessful();
            return result;
        } finally {db.endTransaction();}
    }

    static boolean finish(SQLiteDatabase db,long route,long row,String state,JSONObject fix){
        ContentValues v=new ContentValues();
        v.put("fixState",state);
        if(fix!=null)v.put("fix",fix.toString());
        return db.update("shots",v,"route=? AND rowid=? AND fixState='pending'",
                new String[]{Long.toString(route),Long.toString(row)})==1;
    }
    static JSONObject attach(SQLiteDatabase db,long route,JSONObject payload)throws JSONException {
        JSONArray points=payload.getJSONArray("points"),shots=new JSONArray();
        int i=0;
        try(Cursor rows=db.rawQuery("SELECT t,name,source,clock,received,fixState,fix FROM shots WHERE route=? ORDER BY t,rowid",
                new String[]{Long.toString(route)})){
            while(rows.moveToNext()){
                long t=rows.getLong(0);
                JSONObject s=new JSONObject().put("t",t).put("name",rows.getString(1))
                        .put("source",rows.getString(2)).put("timeSource",rows.getString(3))
                        .put("position","unknown");
                if(!rows.isNull(4))s.put("receivedMs",rows.getLong(4));
                if(!rows.isNull(5))s.put("fixStatus",rows.getString(5));
                if(!rows.isNull(6)){
                    JSONObject fix=new JSONObject(rows.getString(6));
                    s.put("position","fix").put("fix",fix)
                            .put("lat",fix.getDouble("lat")).put("lon",fix.getDouble("lon"));
                    shots.put(s);continue;
                }
                // A missed acquisition stays unknown. The PC may explicitly use the continuous track.
                if(!rows.isNull(5)){shots.put(s);continue;}
                while(i<points.length() && points.getJSONObject(i).getLong("t")<t)i++;
                if(i<points.length()){
                    JSONObject b=points.getJSONObject(i);
                    if(b.getLong("t")==t){
                        s.put("position","sample").put("lat",b.getDouble("lat")).put("lon",b.getDouble("lon"));
                    } else if(i>0){
                        JSONObject a=points.getJSONObject(i-1);
                        long gap=b.getLong("t")-a.getLong("t");
                        if(gap>0 && gap<=120000) {
                            double f=(double)(t-a.getLong("t"))/gap;
                            double lon=a.getDouble("lon"), delta=(b.getDouble("lon")-lon+540)%360-180;
                            s.put("position","estimated").put("lat",a.getDouble("lat")*(1-f)+b.getDouble("lat")*f)
                                    .put("lon",(lon+delta*f+540)%360-180);
                        }
                    }
                }
                shots.put(s);
            }
        }
        if(shots.length()!=0)payload.put("shots",shots);
        return payload;
    }

    private ShutterMarks(){}
}
