package app.nefgpstrack;
import android.content.Context;
import android.net.Uri;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import org.json.JSONObject;
final class TrackExport {
    static long export(Context c,Uri uri,long id,String password)throws Exception{
        try(OutputStream out=c.getContentResolver().openOutputStream(uri,"wt")){if(out==null)throw new IllegalStateException("无法打开文件");return write(c,out,id,password);}
    }
    static long write(Context c,OutputStream out,long id,String password)throws Exception{
        JSONObject payload;try(TrackDb db=new TrackDb(c)){if(db.active()==id)throw new IllegalStateException("请先结束当前路径");payload=db.payload(id);}
        org.json.JSONArray shots=payload.optJSONArray("shots");
        if(shots!=null)for(int i=0;i<shots.length();i++)
            if("pending".equals(shots.getJSONObject(i).optString("fixStatus")))
                throw new IllegalStateException("仍在等待快门定位，请稍后导出");
        byte[] salt=ClpCrypto.newSalt(),nonce=ClpCrypto.newNonce(),header=ClpCrypto.header(salt,nonce);
        javax.crypto.Cipher cipher=ClpCrypto.encryptor(password,salt,nonce,header);
        out.write(header);
        java.io.Writer writer=new java.io.OutputStreamWriter(new OutputStream(){
            public void write(int value)throws java.io.IOException{write(new byte[]{(byte)value},0,1);}
            public void write(byte[] bytes,int off,int len)throws java.io.IOException{
                byte[] part=cipher.update(bytes,off,len);
                if(part!=null)out.write(part);
            }
        },StandardCharsets.UTF_8);
        writer.write("{");
        java.util.Iterator<String> keys=payload.keys();
        while(keys.hasNext()){
            String key=keys.next();
            writer.write(JSONObject.quote(key)+":");
            Object value=payload.get(key);
            if(value instanceof org.json.JSONArray){
                org.json.JSONArray rows=(org.json.JSONArray)value;
                writer.write("[");
                for(int i=0;i<rows.length();i++){
                    if(i>0)writer.write(",");
                    writer.write(rows.getJSONObject(i).toString());
                }
                writer.write("]");
            }else writer.write(value instanceof String?JSONObject.quote((String)value):value.toString());
            if(keys.hasNext())writer.write(",");
        }
        writer.write("}");
        writer.flush();
        out.write(cipher.doFinal());
        return payload.getJSONArray("points").length();
    }
}
