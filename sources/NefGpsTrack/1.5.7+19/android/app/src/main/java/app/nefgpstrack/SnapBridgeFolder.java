package app.nefgpstrack;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import androidx.exifinterface.media.ExifInterface;
import java.io.IOException;
import java.io.InputStream;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

/** Only inspect EXIF in the user-selected download directory. Never copy or modify images. */
final class SnapBridgeFolder {
    static final String TREE="snapTree", NAME="snapName";
    private static final DateTimeFormatter LOCAL=DateTimeFormatter
            .ofPattern("uuuu:MM:dd HH:mm:ss",Locale.ROOT).withResolverStyle(ResolverStyle.STRICT);
    private final ContentResolver resolver;
    private final SharedPreferences prefs;
    private final Map<String,String> read=new HashMap<>();
    private long lastRoute;
    private String lastTree;
    volatile String status="";

    SnapBridgeFolder(Context app,SharedPreferences prefs) {
        resolver=app.getContentResolver();
        this.prefs=prefs;
    }

    void choose(Uri tree) {
        String old=prefs.getString(TREE,"");
        if(tree!=null){
            if(!DocumentsContract.isTreeUri(tree))throw new IllegalArgumentException("请选择照片目录");
            String doc=DocumentsContract.getTreeDocumentId(tree);
            String label=doc.substring(Math.max(doc.lastIndexOf('/'),doc.lastIndexOf(':'))+1);
            resolver.takePersistableUriPermission(tree,Intent.FLAG_GRANT_READ_URI_PERMISSION);
            prefs.edit().putString(TREE,tree.toString()).putString(NAME,label).apply();
        } else prefs.edit().remove(TREE).remove(NAME).apply();
        if(!old.isEmpty() && !old.equals(prefs.getString(TREE,""))){
            try{resolver.releasePersistableUriPermission(Uri.parse(old),Intent.FLAG_GRANT_READ_URI_PERMISSION);}
            catch(SecurityException ignored){/* Grant was already revoked. */}
        }
        status="";
    }

    static long timestamp(String model,String date,String fraction,String offset,ZoneId fallback) {
        if(model==null || date==null || !model.toUpperCase(Locale.ROOT)
                .replace(" ","").matches("(NIKON)?ZFC"))return 0;
        try{
            LocalDateTime local=LocalDateTime.parse(date.trim(),LOCAL);
            if(fraction!=null && fraction.trim().matches("[0-9]{1,9}")){
                local=local.withNano(Integer.parseInt((fraction.trim()+"000").substring(0,3))*1000000);
            }
            if(offset!=null && !offset.trim().isEmpty())
                return local.toInstant(ZoneOffset.of(offset.trim())).toEpochMilli();
            if(fallback.getRules().getValidOffsets(local).size()!=1)return 0;
            return local.atZone(fallback).toInstant().toEpochMilli();
        }catch(java.time.DateTimeException invalid){return 0;}
    }

    private long capture(Uri photo,ZoneId zone)throws IOException{
        try(InputStream in=resolver.openInputStream(photo)){
            if(in==null)throw new IOException("无法读取照片");
            ExifInterface exif=new ExifInterface(in);
            return timestamp(exif.getAttribute(ExifInterface.TAG_MODEL),
                    exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL),
                    exif.getAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL),
                    exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL),zone);
        }
    }

    synchronized int scan(TrackDb db,long route,boolean saved,long enabledSince,BooleanSupplier live)throws IOException{
        String value=prefs.getString(TREE,"");
        if(value.isEmpty())throw new IOException("请先选择SnapBridge下载目录");
        Uri tree=Uri.parse(value);
        long start,end;
        ZoneId zone=ZoneId.systemDefault();
        try(Cursor row=db.getReadableDatabase().rawQuery("SELECT started,ended,state,kind,zone FROM routes WHERE id=?",
                new String[]{Long.toString(route)})){
            if(!row.moveToFirst() || !"track".equals(row.getString(3))
                    || !(saved?"saved":"recording").equals(row.getString(2)))
                throw new IOException("请选择连续记录的路径");
            if(!row.isNull(4))zone=ZoneId.of(row.getString(4));
            start=Math.max(enabledSince,row.getLong(0));
            end=saved?row.getLong(1):Long.MAX_VALUE;
        }
        if(lastRoute!=route || !value.equals(lastTree) || saved){
            read.clear(); lastRoute=route; lastTree=value;
        }
        Uri children=DocumentsContract.buildChildDocumentsUriUsingTree(tree,DocumentsContract.getTreeDocumentId(tree));
        String[] fields={Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_LAST_MODIFIED,Document.COLUMN_SIZE};
        int added=0,skipped=0;
        Set<String> listed=new HashSet<>();
        try(Cursor c=resolver.query(children,fields,null,null,null)){
            if(c==null)throw new IOException("无法读取目录，请重新选择");
            while(c.moveToNext()){
                if(!live.getAsBoolean() || !value.equals(prefs.getString(TREE,"")))return added;
                String id=c.getString(0),file=c.getString(1);
                if(id==null || file==null || !file.toLowerCase(Locale.ROOT).matches(".*\\.jpe?g$"))continue;
                long modified=c.getLong(2), size=c.getLong(3);
                if((!saved || enabledSince>0) && modified>0 && modified<start-60000)continue;
                if(!c.isNull(3) && size==0)continue;
                listed.add(id);
                String revision=modified+"/"+size;
                if(!saved && revision.equals(read.get(id)))continue;
                long t;
                try{ t=capture(DocumentsContract.buildDocumentUriUsingTree(tree,id),zone); }
                catch(IOException | IllegalArgumentException e){skipped++;continue;}
                if(t<=0){skipped++;continue;}
                if(t>System.currentTimeMillis() && !saved)continue;
                if(!live.getAsBoolean() || !value.equals(prefs.getString(TREE,"")))return added;
                if(t>=start && t<=end && ShutterMarks.record(db.getWritableDatabase(),route,t,file,"exif",saved))added++;
                if(!saved)read.put(id,revision);
            }
            read.keySet().retainAll(listed);
        }catch(SecurityException e){throw new IOException("目录授权已失效，请重新选择");}
        status=skipped==0?(saved?"已补录"+added+"张":"正在检查新照片"):"有"+skipped+"张缺少有效的Z fc拍摄信息";
        return added;
    }
}
