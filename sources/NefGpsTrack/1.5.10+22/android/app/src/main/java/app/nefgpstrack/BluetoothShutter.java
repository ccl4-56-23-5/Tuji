package app.nefgpstrack;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import java.io.IOException;
import java.time.ZoneId;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

/** One worker per recording session. Closing the socket interrupts both connect and reads. */
@SuppressLint("MissingPermission")
final class BluetoothShutter implements AutoCloseable {
    interface Listener extends BluetoothPhotos.Sink {void phase(String message);}
    private static final UUID SPP=UUID.fromString("00001101-0000-1000-8000-00805f9b34fb");
    private final BluetoothDevice device;
    private final Listener listener;
    private final long identity;
    private final ScheduledExecutorService worker=Executors.newSingleThreadScheduledExecutor();
    private final ScheduledExecutorService timer=Executors.newSingleThreadScheduledExecutor();
    private final AtomicReference<BluetoothSocket> socket=new AtomicReference<>();
    private volatile boolean closed;
    private volatile Thread reader;
    private int failures;
    BluetoothShutter(BluetoothDevice device,long identity,Listener listener){
        this.device=device;this.identity=identity;this.listener=listener;
    }
    void start(){worker.execute(this::run);}
    void wake(){java.util.concurrent.locks.LockSupport.unpark(reader);}
    private void run(){
        reader=Thread.currentThread();
        while(!closed){
            String failure="未接通照片通道";
            try{
                if(device.getBondState()!=BluetoothDevice.BOND_BONDED)break;
                BluetoothSocket link=device.createRfcommSocketToServiceRecord(SPP);
                socket.set(link);
                if(closed)break;
                listener.phase("正在连接照片通道");
                ScheduledFuture<?> limit=timer.schedule(()->drop(link),12,TimeUnit.SECONDS);
                link.connect();
                BluetoothPhotos client=new BluetoothPhotos(link.getInputStream(),link.getOutputStream(),
                        listener,System::currentTimeMillis,ZoneId.systemDefault());
                failure="照片通道未确认";
                client.connect(identity);
                failure="无法读取照片清单";
                client.open();
                limit.cancel(false);
                failures=0;
                failure="照片通道中断";
                while(!closed && socket.get()==link){
                    ScheduledFuture<?> timeout=timer.schedule(()->drop(link),6,TimeUnit.SECONDS);
                    try{client.poll();}finally{timeout.cancel(false);}
                    java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1100));
                }
            }catch(IOException|RuntimeException|LinkageError ignored){
                // GATT and the regular track must stay alive even when SPP is unavailable.
            }finally{drop(socket.get());}
            if(!closed){
                listener.phase(failure);
                java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.SECONDS.toNanos(
                        ++failures==1?6:failures==2?20:60));
            }
        }
        if(!closed)listener.phase("相机已取消配对");
    }
    private void drop(BluetoothSocket link){
        if(link!=null && socket.compareAndSet(link,null))try{link.close();}catch(IOException ignored){}
    }
    @Override public void close(){
        closed=true;drop(socket.get());worker.shutdownNow();timer.shutdownNow();
    }
}
