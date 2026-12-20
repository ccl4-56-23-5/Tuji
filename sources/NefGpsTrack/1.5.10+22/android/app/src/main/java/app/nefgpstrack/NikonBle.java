package app.nefgpstrack;

import android.annotation.SuppressLint;
import android.bluetooth.*;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.UUID;

/** A single, user-selected smart-device connection. All transitions run on the main looper. */
@SuppressLint("MissingPermission") // BleDiscovery checks permissions, guarded() also handles revocation.
@SuppressWarnings("deprecation")
final class NikonBle implements AutoCloseable {
    interface Listener {
        void progress(String message);
        void ready(boolean clock,int battery,String message);
        void failed(String message);
        default void hint(long received){}
    }
    private enum Step { OPEN, MTU, FIND, MODEL, STATUS, PAIR, INITIAL, REPLY, NAME, BOND,
        BATTERY, READY, CLOCK_WRITE, CLOCK_READ, CLOSED }
    private static UUID nikon(String id){return UUID.fromString("0000"+id+"-3dd4-4255-8d62-6dc7b9bd5561");}
    private static UUID standard(String id){return UUID.fromString("0000"+id+"-0000-1000-8000-00805f9b34fb");}
    static final UUID SERVICE=nikon("de00"), PAIR=nikon("2000"), NOTIFY=nikon("2008"),
            NAME=nikon("2002"), CLOCK=nikon("2006"), CCC=standard("2902"), MODEL=standard("2a24"),
            BATTERY=standard("2a19");
    static final UUID STILL=nikon("2020");
    private boolean triedStill,shooting;
    long clientIdentity(){return identity;}
    private final Context app;
    private final Handler loop=new Handler(Looper.getMainLooper());
    private final Listener listener;
    private final ClassicBond bond;
    private final String advertised;
    private final BluetoothDevice selected;
    private final long identity;
    private BluetoothGatt link;
    private BluetoothGattCharacteristic clock;
    private NikonPair pairing;
    private Step step=Step.CLOSED;
    private boolean bonded, statusOK, wrote, exchanged;
    private byte[] pending;
    private int battery=-1;
    private String confirmedName;
    private final Runnable expiry=()->fail(timeoutMessage());
    private final Runnable health=new Runnable(){
        @Override public void run(){
            if(step!=Step.READY || link==null)return;
            guarded(()->{
                BluetoothManager manager=app.getSystemService(BluetoothManager.class);
                if(manager==null || manager.getAdapter()==null || !manager.getAdapter().isEnabled()
                        || manager.getConnectionState(link.getDevice(),BluetoothProfile.GATT)!=BluetoothProfile.STATE_CONNECTED){
                    fail("蓝牙已断开，请重新连接相机");return;
                }
                loop.postDelayed(this,2000);
            });
        }
    };
    private String timeoutMessage(){
        if(step==Step.CLOCK_READ || step==Step.CLOCK_WRITE)return "蓝牙校时超时，未确认机身时间";
        if(step==Step.BOND)return "系统配对超时，请在机身和手机上核对配对码";
        return "相机未响应，请确认已进入智能设备配对模式，或重新扫描";
    }
    NikonBle(Context context,BluetoothDevice target,String name,Listener output){
        app=context.getApplicationContext();selected=target;advertised=name;listener=output;
        bond=new ClassicBond(app);
        SharedPreferences settings=app.getSharedPreferences("zfc",Context.MODE_PRIVATE);
        long own=settings.getLong("bleIdentity",0);
        if(own==0){
            do{own=new SecureRandom().nextLong();}while(own==0);
            settings.edit().putLong("bleIdentity",own).apply();
        }
        identity=own;
    }

    static boolean matches(String advertised,String model){
        if(model!=null && !model.trim().isEmpty())return BleDiscovery.cameraName(model,false)!=null;
        return BleDiscovery.cameraName(advertised,false)!=null;
    }
    private void guarded(Runnable op){
        try{op.run();}
        catch(SecurityException e){fail(BleDiscovery.denied());}
        catch(LinkageError e){fail("此手机无法载入蓝牙配对组件，请改用Wi-Fi");}
        catch(IllegalStateException e){fail(e.getMessage()!=null && e.getMessage().matches(".*[一-龥].*")?
                e.getMessage():"蓝牙未就绪，请重新连接");}
        catch(RuntimeException e){fail("无法使用蓝牙，请检查权限和相机状态");}
    }
    private void waitFor(Step next){
        step=next;
        loop.removeCallbacks(expiry);
        loop.removeCallbacks(health);
        if(next==Step.READY)loop.postDelayed(health,2000);
        if(next!=Step.READY && next!=Step.CLOSED)loop.postDelayed(expiry,next==Step.BOND?95000:next==Step.OPEN?25000:12000);
    }
    private void check(boolean ok){if(!ok)throw new IllegalStateException("相机不支持此蓝牙操作，请确认配对模式");}
    BluetoothDevice peer(){return link==null?null:link.getDevice();}
    void start(){guarded(()->open(selected));}
    private void open(BluetoothDevice target){
        if(!BleDiscovery.authorized(app))throw new SecurityException();
        // A previous system bond replaces only the pairing dialog. The GATT
        // service, model, session and clock properties are checked on every open.
        boolean paired=target.getBondState()==BluetoothDevice.BOND_BONDED;
        if(bonded && !paired){fail("系统已取消相机配对，请重新选择相机");return;}
        bonded=paired;
        waitFor(Step.OPEN);
        statusOK=wrote=exchanged=false;pending=null;clock=null;
        link=target.connectGatt(app,false,callbacks,BluetoothDevice.TRANSPORT_LE);
        check(link!=null);
    }
    private void discover(){waitFor(Step.FIND);check(link.discoverServices());}
    private BluetoothGattCharacteristic characteristic(UUID service,UUID value){
        BluetoothGattService s=link.getService(service);
        return s==null?null:s.getCharacteristic(value);
    }
    static boolean supports(BluetoothGattCharacteristic c,int property){
        return c!=null && (c.getProperties()&property)!=0;
    }
    private void services(){
        check(link.getService(SERVICE)!=null);
        BluetoothGattCharacteristic model=characteristic(standard("180a"),MODEL);
        if(supports(model,BluetoothGattCharacteristic.PROPERTY_READ)){
            waitFor(Step.MODEL);check(link.readCharacteristic(model));
        }else identify(null);
    }
    private void identify(String model){
        if(!matches(advertised,model)){
            fail("无法确认是尼康Z fc，请核对机身名称并重新扫描");return;
        }
        confirmedName=matches(advertised,null)?advertised:model;
        listener.progress(bonded?"正在确认已配对的Z fc…":"正在与Z fc建立蓝牙会话…");
        clock=characteristic(SERVICE,CLOCK);
        subscribe(NOTIFY,Step.STATUS,false);
    }
    private void subscribe(UUID which,Step phase,boolean indicate){
        BluetoothGattCharacteristic chr=characteristic(SERVICE,which);
        check(supports(chr,indicate?BluetoothGattCharacteristic.PROPERTY_INDICATE:BluetoothGattCharacteristic.PROPERTY_NOTIFY));
        BluetoothGattDescriptor ccc=chr.getDescriptor(CCC);
        check(ccc!=null && link.setCharacteristicNotification(chr,true));
        byte[] data=indicate?BluetoothGattDescriptor.ENABLE_INDICATION_VALUE:BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE;
        waitFor(phase);
        if(Build.VERSION.SDK_INT>=33)check(link.writeDescriptor(ccc,data)==BluetoothStatusCodes.SUCCESS);
        else check(ccc.setValue(data) && link.writeDescriptor(ccc));
    }
    private void write(UUID which,Step phase,byte[] data){
        BluetoothGattCharacteristic chr=characteristic(SERVICE,which);
        check(supports(chr,BluetoothGattCharacteristic.PROPERTY_WRITE));
        waitFor(phase);
        int type=BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT;
        if(Build.VERSION.SDK_INT>=33)check(link.writeCharacteristic(chr,data,type)==BluetoothStatusCodes.SUCCESS);
        else {chr.setWriteType(type);check(chr.setValue(data) && link.writeCharacteristic(chr));}
    }
    private void subscribed(UUID which){
        if(step==Step.STATUS && NOTIFY.equals(which))subscribe(PAIR,Step.PAIR,true);
        else if(step==Step.PAIR && PAIR.equals(which)){
            pairing=new NikonPair(identity);
            write(PAIR,Step.INITIAL,pairing.step(null));
        }
    }
    // Optional status indications. Never switch to remote mode or send a shutter command.
    void watchStill(){
        if(step!=Step.READY || triedStill)return;
        triedStill=true;
        try{
            BluetoothGattCharacteristic c=characteristic(SERVICE,STILL);
            boolean indicate=supports(c,BluetoothGattCharacteristic.PROPERTY_INDICATE);
            if(!indicate && !supports(c,BluetoothGattCharacteristic.PROPERTY_NOTIFY))return;
            BluetoothGattDescriptor d=c.getDescriptor(CCC);
            if(d==null || !link.setCharacteristicNotification(c,true))return;
            byte[] value=indicate?BluetoothGattDescriptor.ENABLE_INDICATION_VALUE:
                    BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE;
            if(Build.VERSION.SDK_INT>=33)link.writeDescriptor(d,value);
            else if(d.setValue(value))link.writeDescriptor(d);
        }catch(RuntimeException ignored){} // Not all bodies support remote status in smart-device mode.
    }
    static boolean connectionRequested(byte[] data){
        return data!=null && data.length==2 && (data[1]&15)==1;
    }
    static boolean shooting(byte[] data){
        return data!=null && data.length>=3 && data[0]==1 && data[2]>=1 && data[2]<=3;
    }
    private void notification(UUID which,byte[] data){
        if(step==Step.READY || step==Step.CLOCK_READ || step==Step.CLOCK_WRITE){
            if(NOTIFY.equals(which) && connectionRequested(data))listener.hint(System.currentTimeMillis());
            if(STILL.equals(which)){
                boolean active=shooting(data);
                if(active && !shooting)listener.hint(System.currentTimeMillis());
                shooting=active;
            }
            return;
        }
        if(step!=Step.INITIAL && step!=Step.REPLY)return;
        if(NOTIFY.equals(which) && Arrays.equals(data,new byte[]{1,0})){
            statusOK=true;
        }else if(PAIR.equals(which) && data!=null && data.length==17 && data[0]==(step==Step.INITIAL?2:4)){
            pending=data;
        }
        advance();
    }
    // An indication can arrive before the preceding Android write callback.
    private void advance(){
        if(!wrote)return;
        if(pending!=null && !exchanged){
            byte[] reply=pairing.step(pending);
            pending=null;
            if(step==Step.INITIAL){
                wrote=false;
                write(PAIR,Step.REPLY,reply);return;
            }
            exchanged=true;
            pairing.close();pairing=null;
        }
        if(exchanged && statusOK){
            write(NAME,Step.NAME,Arrays.copyOf("Tuji".getBytes(StandardCharsets.US_ASCII),32));
        }
    }
    private void named(){
        if(bonded){
            if(peer().getBondState()!=BluetoothDevice.BOND_BONDED){
                fail("系统已取消相机配对，请重新选择相机");return;
            }
            BluetoothGattCharacteristic c=characteristic(standard("180f"),BATTERY);
            if(supports(c,BluetoothGattCharacteristic.PROPERTY_READ)){
                waitFor(Step.BATTERY);
                if(link.readCharacteristic(c))return;
            }
            ready(null);return;
        }
        waitFor(Step.BOND);
        releaseGatt();
        listener.progress("请在相机和手机上核对并确认配对码");
        bond.begin(selected,confirmedName,error->{
            if(step!=Step.BOND)return;
            guarded(()->{
                if(!error.isEmpty()){fail(error);return;}
                BluetoothDevice peer=bond.paired();
                if(peer==null){fail("未确认相机绑定，请重新扫描");return;}
                bond.close();bonded=true;
                listener.progress("已完成系统配对，正在重新连接Z fc…");
                loop.postDelayed(()->{if(step==Step.BOND)guarded(()->open(peer));},900);
            });
        });
    }
    private void ready(String message){
        waitFor(Step.READY);
        boolean canWrite=supports(clock,BluetoothGattCharacteristic.PROPERTY_WRITE);
        if(message==null)message=canWrite?"蓝牙已连接，可尝试校时":"蓝牙已连接，机身未提供可写时钟";
        listener.ready(canWrite,battery,message);
    }
    void sync(){
        if(step!=Step.READY)return;
        guarded(()->write(CLOCK,Step.CLOCK_WRITE,BleClock.encode(Instant.now(),ZoneId.systemDefault())));
    }
    private void written(UUID which,int result){
        if(step==Step.CLOCK_WRITE && CLOCK.equals(which)){
            if(result!=BluetoothGatt.GATT_SUCCESS){ready("蓝牙校时请求被拒绝，请检查机身");return;}
            if(supports(clock,BluetoothGattCharacteristic.PROPERTY_READ)){
                waitFor(Step.CLOCK_READ);
                if(link.readCharacteristic(clock))return;
            }
            ready("校时请求已送达，机身未回读，请核对相机时间");return;
        }
        check(result==BluetoothGatt.GATT_SUCCESS);
        if((step==Step.INITIAL || step==Step.REPLY) && PAIR.equals(which)){
            wrote=true;advance();
        }else if(step==Step.NAME && NAME.equals(which))named();
    }
    private void read(UUID which,byte[] data,int result){
        boolean ok=result==BluetoothGatt.GATT_SUCCESS && data!=null;
        if(step==Step.MODEL && MODEL.equals(which)){
            identify(ok?new String(data,StandardCharsets.UTF_8).replace("\0","").trim():null);
        }else if(step==Step.BATTERY && BATTERY.equals(which)){
            if(ok && data.length==1 && Byte.toUnsignedInt(data[0])<=100)battery=Byte.toUnsignedInt(data[0]);
            ready(null);
        }else if(step==Step.CLOCK_READ && CLOCK.equals(which)){
            ready(ok && BleClock.trusted(data,Instant.now(),ZoneId.systemDefault())?
                    "蓝牙校时完成，机身时间已回读":"回读未确认，请在机身上核对时间");
        }
    }
    private void fail(String message){
        close();listener.failed(message);
    }
    private void releaseGatt(){
        BluetoothGatt old=link;link=null;
        if(old!=null){
            try{old.disconnect();}catch(RuntimeException ignored){}
            try{old.close();}catch(RuntimeException ignored){}
        }
        if(pairing!=null){pairing.close();pairing=null;}
    }
    @Override public void close(){
        waitFor(Step.CLOSED);bond.close();releaseGatt();
    }
    private void dispatch(BluetoothGatt g,Runnable task){
        loop.post(()->{if(g==link && step!=Step.CLOSED)guarded(task);});
    }
    private final BluetoothGattCallback callbacks=new BluetoothGattCallback(){
        @Override public void onConnectionStateChange(BluetoothGatt g,int result,int state){
            dispatch(g,()->{
                if(result!=BluetoothGatt.GATT_SUCCESS || state==BluetoothProfile.STATE_DISCONNECTED){
                    fail("蓝牙已断开，请检查机身配对状态后重新扫描");return;
                }
                if(state==BluetoothProfile.STATE_CONNECTED && step==Step.OPEN){
                    waitFor(Step.MTU);check(g.requestMtu(64));
                }
            });
        }
        @Override public void onMtuChanged(BluetoothGatt g,int mtu,int result){
            dispatch(g,()->{if(step==Step.MTU){
                if(result!=BluetoothGatt.GATT_SUCCESS || mtu<35){fail("蓝牙传输长度不足，无法完成配对");return;}
                discover();
            }});
        }
        @Override public void onServicesDiscovered(BluetoothGatt g,int result){
            dispatch(g,()->{if(step==Step.FIND){check(result==BluetoothGatt.GATT_SUCCESS);services();}});
        }
        @Override public void onDescriptorWrite(BluetoothGatt g,BluetoothGattDescriptor d,int result){
            dispatch(g,()->{
                UUID which=d.getCharacteristic().getUuid();
                if(STILL.equals(which))return;
                check(result==BluetoothGatt.GATT_SUCCESS);subscribed(which);
            });
        }
        @Override public void onCharacteristicWrite(BluetoothGatt g,BluetoothGattCharacteristic c,int result){
            dispatch(g,()->written(c.getUuid(),result));
        }
        @Override public void onCharacteristicRead(BluetoothGatt g,BluetoothGattCharacteristic c,int result){
            onCharacteristicRead(g,c,c.getValue(),result);
        }
        @Override public void onCharacteristicRead(BluetoothGatt g,BluetoothGattCharacteristic c,byte[] value,int result){
            byte[] data=value==null?null:value.clone();
            dispatch(g,()->read(c.getUuid(),data,result));
        }
        @Override public void onCharacteristicChanged(BluetoothGatt g,BluetoothGattCharacteristic c){
            onCharacteristicChanged(g,c,c.getValue());
        }
        @Override public void onCharacteristicChanged(BluetoothGatt g,BluetoothGattCharacteristic c,byte[] value){
            byte[] data=value==null?null:value.clone();
            dispatch(g,()->notification(c.getUuid(),data));
        }
    };
}
