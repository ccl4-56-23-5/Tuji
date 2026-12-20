package app.nefgpstrack;
import static org.junit.Assert.*;
import java.io.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import org.junit.Test;

public class BluetoothPhotosTest implements BluetoothPhotos.Sink {
    final ByteArrayOutputStream wire=new ByteArrayOutputStream();
    final ByteArrayOutputStream requests=new ByteArrayOutputStream();
    final List<NikonPtp.Shot> photos=new ArrayList<>();
    long clock=Instant.parse("2026-12-20T12:00:00Z").toEpochMilli();
    int candidates;
    String source;
    public void baseline(String via){source=via;}
    public void candidate(long received){candidates++;}
    public void photo(NikonPtp.Shot shot){photos.add(shot);}
    static ByteBuffer buf(){return ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN);}
    static void text(ByteBuffer b,String s){
        b.put((byte)(s.length()+1)).put(s.getBytes(StandardCharsets.UTF_16LE)).putShort((short)0);
    }
    void packet(int type,int op,int tx,ByteBuffer b)throws Exception{
        int size=b.position()+12;
        wire.write(buf().putShort((short)0xa5a5).put((byte)1).put((byte)1).putInt(size)
                .putInt(size).putShort((short)type).putShort((short)op).putInt(tx).array(),0,20);
        wire.write(b.array(),0,b.position());
    }
    void reply(int tx,int op,ByteBuffer data)throws Exception{
        if(data!=null)packet(2,op,tx,data);
        packet(3,0x2001,tx,buf());
    }
    ByteBuffer list(int...ids){
        ByteBuffer b=buf();b.position(40);b.putInt(ids.length).putInt(0);
        for(int id:ids)b.putInt(id).putInt(0);
        return b.putLong(0);
    }
    ByteBuffer info(String name,String time){
        ByteBuffer b=buf().putInt(1).putShort((short)0x3801);
        b.position(52);text(b,name);text(b,time);return b;
    }
    void initial()throws Exception{
        ByteBuffer b=buf();b.position(8);text(b,"Nikon");
        b.putShort((short)0).putInt(3).putShort((short)0x1008).putShort((short)0x9521).putShort((short)0x1007);
        for(int i=0;i<4;i++)b.putInt(0);
        text(b,"Nikon Corporation");text(b,"NIKON Z fc");
        reply(0,0x1001,b);reply(0,0x1002,null);
    }
    BluetoothPhotos client(){
        return new BluetoothPhotos(new ByteArrayInputStream(wire.toByteArray()){
            @Override public int read(byte[] b,int off,int n){return super.read(b,off,Math.min(3,n));}
        },requests,this,()->clock,ZoneOffset.UTC);
    }
    @Test public void fragmentedListAndBurstExcludeBacklogAndReplay()throws Exception{
        initial();reply(1,0x9521,list(1));
        reply(2,0x9521,list(1,2,3,4,5,6));
        reply(3,0x1008,info("OLD.JPG","20261220T115958"));
        reply(4,0x1008,info("DSC_1.JPG","20261220T120001"));
        reply(5,0x1008,info("DSC_1.NEF","20261220T120001"));
        reply(6,0x1008,info("DSC_2.NEF","20261220T120001"));
        reply(7,0x1008,info("MOV.MOV","20261220T120001"));
        reply(8,0x9521,list(1,2,3,4,5,6));
        BluetoothPhotos p=client();p.open();assertEquals("待传清单",source);
        assertEquals(0,candidates);clock+=1500;p.poll();p.poll();
        assertEquals(1,candidates);assertEquals(3,photos.size());
        assertEquals("DSC_2.NEF",photos.get(2).filename);
        assertEquals(500,photos.get(0).receivedMs-photos.get(0).capturedMs);
        ByteBuffer r=ByteBuffer.wrap(requests.toByteArray()).order(ByteOrder.LITTLE_ENDIAN);
        for(int op:new int[]{0x1001,0x1002,0x9521,0x9521,0x1008,0x1008,0x1008,0x1008,0x1008,0x9521}){
            int start=r.position();assertEquals(0xa5a5,r.getShort()&65535);
            assertEquals(1,r.get());assertEquals(1,r.get());int size=r.getInt();
            assertEquals(size,r.getInt());assertEquals(1,r.getShort());assertEquals(op,r.getShort()&65535);
            r.position(start+8+size);
        }
        assertFalse(r.hasRemaining());
    }
    @Test public void rejectedQueueFallsBackAndLostResponseThrows()throws Exception{
        initial();packet(3,0x2005,1,buf());
        reply(2,0x1007,buf().putInt(1).putInt(7));
        reply(3,0x1007,buf().putInt(2).putInt(7).putInt(8));
        reply(4,0x1008,info("DSC_8.NEF","20261220T120001"));
        BluetoothPhotos p=client();p.open();clock+=1800;p.poll();
        assertEquals("存储卡清单",source);assertEquals(1,photos.size());
        assertThrows(EOFException.class,p::poll);
    }
    @Test public void splitOuterFramesAssembleBeforeParsing()throws Exception{
        initial();byte[] items=list(1,2).array();
        wire.write(buf().putShort((short)0xa5a5).put((byte)1).put((byte)0).putInt(32)
            .putInt(84).putShort((short)2).putShort((short)0x9521).putInt(1).array(),0,20);
        wire.write(items,0,20);
        wire.write(buf().putShort((short)0xa5a5).put((byte)1).put((byte)1).putInt(52).array(),0,8);
        wire.write(items,20,52);
        packet(3,0x2001,1,buf());reply(2,0x9521,list(1,2));
        BluetoothPhotos client=client();client.open();client.poll();
        assertEquals(0,candidates);
    }
    @Test public void malformedAndStaleResponsesCannotCreateMarkers()throws Exception{
        ByteBuffer negative=buf().putInt(-1),shortHeader=buf().putInt(43);
        negative.flip();shortHeader.flip();
        assertThrows(IOException.class,()->BluetoothPhotos.handles(negative,false));
        assertThrows(IOException.class,()->BluetoothPhotos.handles(shortHeader,true));
        initial();reply(88,0x9521,list(7));assertThrows(IOException.class,client()::open);
        assertTrue(photos.isEmpty());
    }
    @Test public void hintsAreNotPhotos(){
        assertFalse(NikonBle.connectionRequested(new byte[]{1,0}));
        assertFalse(NikonBle.connectionRequested(new byte[]{16,0}));
        assertTrue(NikonBle.connectionRequested(new byte[]{0,1}));
        assertFalse(NikonBle.shooting(new byte[]{1,0,0}));
        assertTrue(NikonBle.shooting(new byte[]{1,0,1}));
        assertEquals(1200,CameraLink.arrival(1000,2000,1200));
        assertEquals(2000,CameraLink.arrival(1000,2000,800));
        assertEquals(5000,CameraLink.arrival(1000,5000,1200));
    }
}
