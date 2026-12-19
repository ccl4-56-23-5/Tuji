package app.nefgpstrack;

import java.security.SecureRandom;

/** Normal smart-device pairing. Never imports an identity or bond from another app. */
final class NikonPair implements AutoCloseable {
    static { System.loadLibrary("tuji_camera"); }
    private long client;
    private int expected;

    NikonPair(long identity) {
        client=create(new SecureRandom().nextLong(),identity);
        if(client==0)throw new IllegalStateException("蓝牙配对初始化失败");
    }
    byte[] step(byte[] in) {
        if(client==0 || (in==null?expected!=0:in.length!=17 || in[0]!=expected || expected==0))
            throw new IllegalStateException("蓝牙配对顺序不符，请重试");
        byte[] value=next(client,in);
        if(value==null || (expected==4?value.length!=0:value.length!=17 || value[0]!=expected+1))
            throw new IllegalStateException("机身未确认本次配对，请重新进入配对模式");
        expected+=2;
        return value;
    }
    @Override public void close(){if(client!=0){destroy(client); client=0;}}
    private static native long create(long nonce,long identity);
    private static native byte[] next(long handle,byte[] input);
    private static native void destroy(long handle);
}
