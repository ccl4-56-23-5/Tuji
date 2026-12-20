package app.nefgpstrack;

import java.io.*;
import java.nio.*;
import java.time.ZoneId;
import java.util.*;
import java.util.function.LongSupplier;

/** Read-only PTP over the bonded classic link. No image downloads or queue acknowledgements. */
final class BluetoothPhotos {
    interface Sink {
        void baseline(String source);
        void candidate(long received);
        void photo(NikonPtp.Shot shot);
    }
    private static final int LIST=0x9521, HANDLES=0x1007, INFO=0x1008;
    private static final int LIMIT=1024*1024;
    private final DataInputStream in;
    private final OutputStream out;
    private final Sink sink;
    private final LongSupplier now;
    private final ZoneId zone;
    private int tx;
    private boolean queue;
    private final Set<Integer> seen=new HashSet<>();
    private final LinkedHashMap<Integer,Long> pending=new LinkedHashMap<>();
    private long baselineTime;
    BluetoothPhotos(InputStream in, OutputStream out, Sink sink, LongSupplier now, ZoneId zone){
        this.in=new DataInputStream(in);this.out=out;this.sink=sink;this.now=now;this.zone=zone;
    }
    private static ByteBuffer buf(int size){return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);}
    private ByteBuffer read(int size)throws IOException{
        check(size>=0 && size<=LIMIT);
        ByteBuffer b=buf(size);in.readFully(b.array());return b;
    }
    private static void check(boolean ok)throws IOException{if(!ok)throw new IOException("蓝牙照片数据不完整");}
    private static int u16(ByteBuffer b){return Short.toUnsignedInt(b.getShort());}

    // The existing client verifies the camera at both stages. Never continue after rejection.
    void connect(long identity)throws IOException{
        try(NikonPair client=new NikonPair(identity)){
            byte[] next=client.step(null);
            for(int stage=1;stage<=3;stage+=2){
                check(next.length==17 && next[0]==stage);
                out.write(buf(24).putShort((short)0xa1a1).putShort((short)stage).putInt(16).put(next,1,16).array());
                out.flush();
                ByteBuffer h=read(8);
                check(u16(h)==0xa2a2 && u16(h)==stage+1 && h.getInt()==16);
                byte[] answer=new byte[17];answer[0]=(byte)(stage+1);
                in.readFully(answer,1,16);
                next=client.step(answer);
            }
            check(next.length==0);
        }
    }
    private static final class Response extends IOException {
        final int code;
        Response(int code){super("相机拒绝蓝牙照片请求");this.code=code;}
    }
    private ByteBuffer command(int op,int...args)throws IOException{
        int id=tx++,size=12+4*args.length;
        ByteBuffer cmd=buf(size+8).putShort((short)0xa5a5).put((byte)1).put((byte)1).putInt(size)
            .putInt(size).putShort((short)1).putShort((short)op).putInt(id);
        for(int arg:args)cmd.putInt(arg);
        out.write(cmd.array());out.flush();
        ByteBuffer data=null;
        for(int i=0;i<4096;i++){
            ByteBuffer h=read(8);
            check(u16(h)==0xa5a5);
            int channel=h.get()&255,flag=h.get()&255;
            ByteBuffer b=read(h.getInt());
            check(b.remaining()>=12);
            int total=b.getInt(),type=u16(b),code=u16(b),tid=b.getInt();
            check(total>=b.limit() && total<=LIMIT);
            if(type==4 && channel==2 && total==b.limit()){
                if(code==0x4002 && b.remaining()>=4 && baselineTime!=0)enqueue(b.getInt(),now.getAsLong());
                continue;
            }
            check((channel==1 || channel==2) && tid==id);
            if(type==2){
                check(code==op && data==null);
                // An outer fragment can contain only part of a PTP data container.
                data=buf(total-12);
                data.put(b);
                while(data.hasRemaining()){
                    check(flag==0);
                    ByteBuffer continuation=read(8);
                    check(u16(continuation)==0xa5a5 && (continuation.get()&255)==channel);
                    flag=continuation.get()&255;
                    int sizePart=continuation.getInt();
                    check(sizePart>0 && sizePart<=data.remaining());
                    data.put(read(sizePart));
                }
                data.flip();
            }else{
                check(type==3 && total==b.limit());
                if(code!=0x2001)throw new Response(code);
                return data==null?buf(0):data;
            }
        }
        throw new IOException("相机响应超限");
    }
    static Set<Integer> handles(ByteBuffer data,boolean queue)throws IOException{
        data.order(ByteOrder.LITTLE_ENDIAN);
        check(data.remaining()>=(queue?48:4));
        if(queue)data.position(data.position()+40);
        int count=data.getInt();
        if(queue)data.getInt();
        int stride=queue?8:4;
        check(count>=0 && count<=65536 && (data.remaining()==count*stride ||
                (queue && data.remaining()==count*stride+8)));
        Set<Integer> set=new LinkedHashSet<>();
        for(int i=0;i<count;i++){
            int id=data.getInt();
            if(id!=0 && id!=-1)set.add(id);
            if(queue)data.getInt();
        }
        return set;
    }
    private Set<Integer> list()throws IOException{
        return handles(queue?command(LIST,0):command(HANDLES,-1,0,0),queue);
    }
    void open()throws IOException{
        ByteBuffer d=command(0x1001);
        NikonPtp.skip(d,8);NikonPtp.string(d);NikonPtp.skip(d,2);
        Set<Integer> ops=NikonPtp.list(d);
        for(int i=0;i<4;i++)NikonPtp.list(d);
        String maker=NikonPtp.string(d).trim().toUpperCase(Locale.ROOT);
        String model=NikonPtp.string(d).replace(" ","").toUpperCase(Locale.ROOT);
        check((maker.equals("NIKON") || maker.equals("NIKON CORPORATION")) &&
              (model.equals("NIKONZFC") || model.equals("ZFC")));
        if(!ops.contains(INFO) || !(ops.contains(LIST)||ops.contains(HANDLES)))
            throw new IOException("机身未开放照片信息");
        tx=0;
        command(0x1002,1);
        queue=ops.contains(LIST);
        try{seen.addAll(list());}
        catch(Response rejected){
            if(!queue || !ops.contains(HANDLES) || rejected.code==0x2019)throw rejected;
            queue=false;seen.addAll(list());
        }
        baselineTime=now.getAsLong();
        sink.baseline(queue?"待传清单":"存储卡清单");
    }
    private void enqueue(int id,long received)throws IOException{
        if(id==0 || id==-1 || seen.contains(id) || pending.containsKey(id))return;
        check(pending.size()<256 && seen.size()<131072);
        if(pending.isEmpty())sink.candidate(received);
        pending.put(id,received);
    }
    void poll()throws IOException{
        try{
            if(pending.isEmpty()){
                Set<Integer> entries=list();
                long received=now.getAsLong();
                for(int id:entries)enqueue(id,received);
            }
            for(int i=0;i<24 && !pending.isEmpty();i++){
                int id=pending.keySet().iterator().next();
                long received=pending.get(id);
                NikonPtp.Photo photo;
                try{photo=NikonPtp.metadata(command(INFO,id));}
                catch(Response err){
                    if(err.code!=0x2009)throw err;
                    if(now.getAsLong()-received<2500)return;
                    photo=null;
                }
                seen.add(id);pending.remove(id);
                if(photo==null)continue;
                long at=NikonPtp.parseTime(photo.date,zone);
                if(at<=0 || at/1000<baselineTime/1000 || at>received || received-at>5000)continue;
                sink.photo(new NikonPtp.Shot(photo.filename,received,at,Integer.toUnsignedLong(id)));
            }
        }catch(Response busy){if(busy.code!=0x2019)throw busy;}
    }
}
