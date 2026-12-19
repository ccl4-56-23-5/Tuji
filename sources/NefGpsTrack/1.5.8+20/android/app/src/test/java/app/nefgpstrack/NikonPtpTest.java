package app.nefgpstrack;

import org.junit.Test;

import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class NikonPtpTest {
    private static ByteBuffer buf() {
        return ByteBuffer.allocate(1024).order(ByteOrder.LITTLE_ENDIAN);
    }

    private static void packet(Socket socket, int type, ByteBuffer contents) throws IOException {
        int length = 8 + contents.position();
        socket.getOutputStream().write(buf().putInt(length).putInt(type)
                .put(contents.array(), 0, contents.position()).array(), 0, length);
    }

    private static ByteBuffer take(Socket socket, int type) throws IOException {
        DataInputStream input = new DataInputStream(socket.getInputStream());
        int length = Integer.reverseBytes(input.readInt());
        assertEquals(type, Integer.reverseBytes(input.readInt()));
        ByteBuffer body = buf();
        input.readFully(body.array(), 0, length - 8);
        body.limit(length - 8);
        return body;
    }

    private static ByteBuffer text(ByteBuffer data, String value) {
        return data.put((byte) (value.length() + 1)).put((value + "\0").getBytes(StandardCharsets.UTF_16LE));
    }

    private static ByteBuffer ids(ByteBuffer data, int... values) {
        data.putInt(values.length);
        for (int value : values) data.putShort((short) value);
        return data;
    }

    private static ByteBuffer info(String model) {
        ByteBuffer result = buf().putLong(0).put((byte) 0).putShort((short) 0);
        ids(result, 0x1008, 0x1014, 0x1015, 0x1016, 0x941c, 0x90c7);
        ids(result, 0x4002);
        ids(result, 0x5011);
        ids(result);
        ids(result);
        text(result, "NIKON CORPORATION");
        return text(result, model);
    }

    private static ByteBuffer photo(String name, String date) {
        ByteBuffer data = buf().putInt(1).putShort((short) 0x3801);
        data.position(38);
        data.putInt(10);
        data.position(52);
        text(data, name);
        return text(data, date);
    }

    private static void request(Socket cmd, int id, int op, int... params) throws IOException {
        ByteBuffer q = take(cmd, 6);
        assertEquals(op == 0x1016 ? 2 : 1, q.getInt());
        assertEquals(op, q.getShort() & 0xffff);
        assertEquals(id, q.getInt());
        for (int parameter : params) assertEquals(parameter, q.getInt());
        assertFalse(q.hasRemaining());
    }

    private static void status(Socket cmd, int id, int code) throws IOException {
        packet(cmd, 7, buf().putShort((short) code).putInt(id));
    }

    private static void data(Socket cmd, int id, ByteBuffer data) throws IOException {
        int n = data.position();
        packet(cmd, 9, buf().putInt(id).putLong(n));
        packet(cmd, 10, buf().putInt(id).put(data.array(), 0, n / 2));
        packet(cmd, 12, buf().putInt(id).put(data.array(), n / 2, n - n / 2));
        status(cmd, id, 0x2001);
    }

    interface Scenario {
        void run(Socket command, Socket event) throws Exception;
    }

    interface Client {
        void run(NikonPtp ptp) throws Exception;
    }

    private static void simulate(String model, Scenario server, Client client) throws Exception {
        try (ServerSocket listener = new ServerSocket(0, 2, InetAddress.getLoopbackAddress())) {
            listener.setSoTimeout(15000);
            FutureTask<Void> task = new FutureTask<>(() -> {
                try (Socket cmd = listener.accept()) {
                    cmd.setSoTimeout(15000);
                    cmd.setTcpNoDelay(true);
                    ByteBuffer hello = take(cmd, 1);
                    assertEquals(0x10000, hello.getInt(hello.limit() - 4));
                    if (model == null) {
                        packet(cmd, 5, buf().putInt(1));
                        return null;
                    }
                    packet(cmd, 2, buf().putInt(23).put(new byte[16]).putShort((short) 0).putInt(0x10000));
                    try (Socket event = listener.accept()) {
                        event.setSoTimeout(15000);
                        assertEquals(23, take(event, 3).getInt());
                        packet(event, 4, buf());
                        request(cmd, 0, 0x1002, 1);
                        status(cmd, 0, 0x2001);
                        request(cmd, 1, 0x1001);
                        data(cmd, 1, info(model));
                        server.run(cmd, event);
                    }
                }
                return null;
            });
            Thread worker = new Thread(task);
            worker.setDaemon(true);
            worker.start();
            try (Socket cmd = new Socket();
                 NikonPtp ptp = new NikonPtp(cmd, new Socket(), new UUID(1, 2))) {
                cmd.connect(listener.getLocalSocketAddress(), 15000);
                cmd.setSoTimeout(15000);
                cmd.setTcpNoDelay(true);
                client.run(ptp);
            } finally {
                task.get(20, TimeUnit.SECONDS);
            }
        }
    }

    private static void clockDesc(Socket cmd, boolean writable) throws IOException {
        request(cmd, 2, 0x1014, 0x5011);
        ByteBuffer desc = buf().putShort((short) 0x5011).putShort((short) 0xffff)
                .put((byte) (writable ? 1 : 0)).put((byte) 0);
        data(cmd, 2, text(desc, "20010101T000000.0").put((byte) 0));
    }

    private static String setClock(Socket cmd, boolean echo) throws IOException {
        request(cmd, 4, 0x1016, 0x5011);
        ByteBuffer start = take(cmd, 9);
        assertEquals(4, start.getInt());
        ByteBuffer end = take(cmd, 12);
        assertEquals(4, end.getInt());
        assertEquals(start.getLong(), end.remaining());
        assertEquals(18, end.get() & 255);
        String value = new String(end.array(), 5, 34, StandardCharsets.UTF_16LE);
        assertTrue(value.matches("\\d{8}T\\d{6}\\.0"));
        assertEquals(0, end.getShort(39));
        status(cmd, 4, 0x2001);
        request(cmd, 5, 0x1015, 0x5011);
        data(cmd, 5, text(buf(), echo ? value : "20010101T000000"));
        return value;
    }

    private static void initialQueue(Socket cmd) throws IOException {
        request(cmd, 3, 0x941c);
        data(cmd, 3, buf().putInt(1).putShort((short) 0x4002).putShort((short) 1).putInt(88));
    }

    @Test public void syncAndBurstKeepSeparateFramesButMergeRawJpegAndIgnoreOldHandles() throws Exception {
        simulate("NIKON Z fc", (cmd, event) -> {
            clockDesc(cmd, true);
            initialQueue(cmd);
            String date = setClock(cmd, true);
            request(cmd, 6, 0x941c);
            ByteBuffer events = buf().putInt(6);
            for (int h : new int[]{88, 101, 102, 103, 104, 103}) {
                events.putShort((short) 0x4002).putShort((short) 1).putInt(h);
            }
            data(cmd, 6, events);
            int transaction = 7;
            for (String name : new String[]{"DSC_1001.NEF", "DSC_1001.JPG", "DSC_1002.JPG", "DSC_1003.MOV"}) {
                request(cmd, transaction, 0x1008, transaction + 94);
                data(cmd, transaction++, photo(name, date));
            }
        }, ptp -> {
            assertEquals("NIKON Z fc", ptp.open());
            assertTrue(ptp.canSync());
            ptp.syncClock();
            List<NikonPtp.Shot> shots = new ArrayList<>();
            ptp.poll(shots::add);
            assertEquals(2, shots.size());
            assertEquals("DSC_1001.NEF", shots.get(0).filename);
            assertEquals(103, shots.get(1).handle);
            assertTrue(shots.get(0).capturedMs > 0);
            assertEquals(shots.get(0).capturedMs, shots.get(1).capturedMs);
        });
    }

    @Test public void fallbackAndStandardEventBusyRetryWithoutClockTrust() throws Exception {
        simulate("Zfc", (cmd, event) -> {
            clockDesc(cmd, false);
            request(cmd, 3, 0x941c);
            status(cmd, 3, 0x2005);
            request(cmd, 4, 0x90c7);
            data(cmd, 4, buf().putShort((short) 0));
            request(cmd, 5, 0x90c7);
            packet(event, 8, buf().putShort((short) 0x4002).putInt(-1).putInt(91));
            data(cmd, 5, buf().putShort((short) 1).putShort((short) 0x4002).putInt(90));
            request(cmd, 6, 0x1008, 90);
            status(cmd, 6, 0x2019);
            request(cmd, 7, 0x90c7);
            data(cmd, 7, buf().putShort((short) 0));
            request(cmd, 8, 0x1008, 90);
            data(cmd, 8, photo("A.NEF", "20010101T000000"));
            request(cmd, 9, 0x1008, 91);
            data(cmd, 9, photo("B.NEF", "20010101T000001"));
        }, ptp -> {
            ptp.open();
            assertFalse(ptp.canSync());
            assertThrows(IOException.class, ptp::syncClock);
            List<NikonPtp.Shot> shots = new ArrayList<>();
            ptp.poll(shots::add);
            assertTrue(shots.isEmpty());
            ptp.poll(shots::add);
            assertEquals(2, shots.size());
            assertEquals(0, shots.get(0).capturedMs);
            assertTrue(shots.get(1).receivedMs >= shots.get(0).receivedMs);
        });
    }

    @Test public void rejectUnverifiedWrite() throws Exception {
        simulate("Z FC", (cmd, event) -> {
            clockDesc(cmd, true);
            initialQueue(cmd);
            setClock(cmd, false);
        }, ptp -> {
            ptp.open();
            assertTrue(assertThrows(IOException.class, ptp::syncClock).getMessage().contains("回读"));
        });
    }

    @Test public void rejectRefusedHandshakeAndWrongModel() throws Exception {
        simulate(null, null, ptp -> assertTrue(assertThrows(IOException.class, ptp::open).getMessage().contains("拒绝")));
        simulate("NIKON Z f", (cmd, event) -> {}, ptp ->
                assertTrue(assertThrows(IOException.class, ptp::open).getMessage().contains("Z fc")));
    }

    @Test public void invalidTransactionFailsClosed() throws Exception {
        simulate("Zfc", (cmd, event) -> {
            request(cmd, 2, 0x1014, 0x5011);
            status(cmd, 99, 0x2001);
        }, ptp -> assertThrows(IOException.class, ptp::open));
    }

    @Test public void rejectInvalidAndAmbiguousTimeKeepFractionAndUtc() {
        assertEquals(123, NikonPtp.parseTime("19700101T080000.123", ZoneOffset.ofHours(8)));
        assertEquals(123, NikonPtp.parseTime("19700101T000000.123Z", ZoneOffset.ofHours(8)));
        assertEquals(0, NikonPtp.parseTime("20250230T120000", ZoneOffset.UTC));
        assertEquals(0, NikonPtp.parseTime("20251102T013000", ZoneId.of("America/New_York")));
        assertEquals(0, NikonPtp.parseTime("20261201T000000", null));
    }
}
