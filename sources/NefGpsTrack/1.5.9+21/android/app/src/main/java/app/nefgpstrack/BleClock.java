package app.nefgpstrack;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;

/** Nikon smart-device clock. Calendar fields are UTC, followed by the local display offsets. */
final class BleClock {
    static byte[] encode(Instant now,ZoneId zone){
        LocalDateTime utc=LocalDateTime.ofInstant(now,ZoneOffset.UTC);
        int offset=zone.getRules().getOffset(now).getTotalSeconds()/60;
        int dst=(int)zone.getRules().getDaylightSavings(now).toMinutes();
        return ByteBuffer.allocate(10).order(ByteOrder.LITTLE_ENDIAN)
                .putShort((short)utc.getYear()).put((byte)utc.getMonthValue()).put((byte)utc.getDayOfMonth())
                .put((byte)utc.getHour()).put((byte)utc.getMinute()).put((byte)utc.getSecond())
                .put((byte)dst).put((byte)(offset/60)).put((byte)Math.abs(offset%60)).array();
    }
    static boolean trusted(byte[] data,Instant now,ZoneId zone){
        if(data==null || data.length!=10)return false;
        try{
            int year=Short.toUnsignedInt(ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).getShort());
            Instant actual=LocalDateTime.of(year,data[2],data[3],data[4],data[5],data[6]).toInstant(ZoneOffset.UTC);
            byte[] wanted=encode(now,zone);
            return Math.abs(now.toEpochMilli()-actual.toEpochMilli())<=2000
                    && data[7]==wanted[7] && data[8]==wanted[8] && data[9]==wanted[9];
        }catch(DateTimeException invalid){return false;}
    }
}
