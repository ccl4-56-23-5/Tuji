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
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import static org.junit.Assert.*;

public class NikonPtpTest {
    private static ByteBuffer buf() {
        return ByteBuffer.allocate(1024).order(ByteOrder.LITTLE_ENDIAN);
    }

    private static void packet(Socket socket, int type, ByteBuffer contents) throws IOException {
        int length = 8 + contents.position();
        socket.getOutputStream().write(ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(length).putInt(type)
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

    private static ByteBuffer info(String model, boolean card) {
        ByteBuffer result = buf().putLong(0).put((byte) 0).putShort((short) 0);
        if (card) ids(result, 0x1007, 0x1008, 0x1014, 0x1015, 0x1016, 0x941c, 0x90c7);
        else ids(result, 0x1008, 0x1014, 0x1015, 0x1016, 0x941c, 0x90c7);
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
        simulate(model, false, server, client);
    }

    private static void simulate(String model, boolean card, Scenario server, Client client) throws Exception {
        simulate(model, card, System::nanoTime, 15_000, server, client);
    }

    private static void simulate(String model, boolean card, LongSupplier nanos, int timeout,
                                 Scenario server, Client client) throws Exception {
        CountDownLatch clientDone = new CountDownLatch(1);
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
                        data(cmd, 1, info(model, card));
                        server.run(cmd, event);
                        // Keep both sockets alive until the client finishes unless
                        // a scenario explicitly simulates a remote half-close.
                        clientDone.await(15, TimeUnit.SECONDS);
                    }
                }
                return null;
            });
            Thread worker = new Thread(task);
            worker.setDaemon(true);
            worker.start();
            try (Socket cmd = new Socket(); Socket event = new Socket();
                 NikonPtp ptp = new NikonPtp(cmd, event, new UUID(1, 2), nanos)) {
                cmd.connect(listener.getLocalSocketAddress(), 15000);
                cmd.setSoTimeout(timeout);
                event.setSoTimeout(timeout);
                cmd.setTcpNoDelay(true);
                client.run(ptp);
            } finally {
                clientDone.countDown();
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

    private static String takeClockWrite(Socket cmd, int id) throws IOException {
        request(cmd, id, 0x1016, 0x5011);
        ByteBuffer start = take(cmd, 9);
        assertEquals(id, start.getInt());
        ByteBuffer end = take(cmd, 12);
        assertEquals(id, end.getInt());
        assertEquals(start.getLong(), end.remaining());
        assertEquals(18, end.get() & 255);
        String value = new String(end.array(), 5, 34, StandardCharsets.UTF_16LE);
        assertTrue(value.matches("\\d{8}T\\d{6}\\.0"));
        assertEquals(0, end.getShort(39));
        return value;
    }

    private static String setClock(Socket cmd, boolean echo) throws IOException {
        String value = takeClockWrite(cmd, 4);
        status(cmd, 4, 0x2001);
        request(cmd, 5, 0x1015, 0x5011);
        data(cmd, 5, text(buf(), echo ? value : "20010101T000000"));
        return value;
    }

    private static void initialQueue(Socket cmd) throws IOException {
        request(cmd, 3, 0x941c);
        data(cmd, 3, buf().putInt(1).putShort((short) 0x4002).putShort((short) 1).putInt(88));
    }

    private static void standardOnly(Socket cmd) throws IOException {
        clockDesc(cmd, true);
        request(cmd, 3, 0x941c);
        status(cmd, 3, 0x2005);
        request(cmd, 4, 0x90c7);
        status(cmd, 4, 0x2005);
    }

    @Test public void eventOrIdleCommandFinIsRecognizedWithoutWaitingForKeepalive() throws Exception {
        for (boolean eventClosed : new boolean[]{true, false}) {
            CountDownLatch closed = new CountDownLatch(1);
            simulate("Zfc", false, () -> 0L, 1000, (cmd, event) -> {
                standardOnly(cmd);
                (eventClosed ? event : cmd).shutdownOutput();
                closed.countDown();
            }, ptp -> {
                ptp.open();
                assertTrue(closed.await(2, TimeUnit.SECONDS));
                IOException error = assertThrows(IOException.class, () -> {
                    for (int i = 0; i < 10; i++) ptp.poll(s -> fail("unexpected exposure"));
                });
                assertTrue(error.getMessage(), error.getMessage().contains("断开"));
                assertFalse(ptp.canSync());
            });
        }
    }

    @Test public void silentCameraTimesOutEvenWithNoVendorQueue() throws Exception {
        AtomicLong now = new AtomicLong();
        simulate("Zfc", false, now::get, 1000, (cmd, event) -> {
            standardOnly(cmd);
            request(cmd, 5, 0x1001);
            // Deliberately do not respond. Both TCP sockets remain open.
        }, ptp -> {
            ptp.open();
            ptp.poll(s -> fail());
            now.set(TimeUnit.SECONDS.toNanos(2));
            IOException error = assertThrows(IOException.class, () -> ptp.poll(s -> fail()));
            assertTrue(error.getMessage(), error.getMessage().contains("超时"));
            assertFalse(ptp.canSync());
        });
    }

    @Test public void unansweredEventPingDoesNotInvalidateLiveCommandResponses() throws Exception {
        AtomicLong now = new AtomicLong();
        simulate("Zfc", false, now::get, 2000, (cmd, event) -> {
            standardOnly(cmd);
            take(event, 13);
            request(cmd, 5, 0x1001);
            status(cmd, 5, 0x2019);
            request(cmd, 6, 0x1001);
            packet(cmd, 13, buf());
            take(cmd, 14);
            data(cmd, 6, info("Zfc", false));
        }, ptp -> {
            ptp.open();
            now.set(TimeUnit.SECONDS.toNanos(16));
            ptp.poll(s -> fail());
            now.set(TimeUnit.SECONDS.toNanos(28));
            ptp.poll(s -> fail());
            assertTrue(ptp.canSync());
        });
    }

    @Test public void fragmentedEventHeaderSurvivesTheShortIdleTimeout() throws Exception {
        CountDownLatch first = new CountDownLatch(1);
        simulate("Zfc", (cmd, event) -> {
            standardOnly(cmd);
            event.getOutputStream().write(8);
            first.countDown();
            Thread.sleep(50);
            event.getOutputStream().write(new byte[]{0, 0, 0, 13, 0, 0, 0});
            take(event, 14);
        }, ptp -> {
            ptp.open();
            assertTrue(first.await(2, TimeUnit.SECONDS));
            ptp.poll(s -> fail());
            assertTrue(ptp.canSync());
        });
    }

    @Test public void eventDisconnectDuringCardImportStopsBeforeNextPhoto() throws Exception {
        AtomicLong now = new AtomicLong();
        simulate("Zfc", true, now::get, 1500, (cmd, event) -> {
            listCard(cmd, 41, 42);
            request(cmd, 5, 0x1008, 41);
            event.shutdownOutput();
            data(cmd, 5, photo("A.NEF", "20250102T080000"));
        }, ptp -> {
            ptp.open();
            List<NikonPtp.Shot> shots = new ArrayList<>();
            IOException failure = assertThrows(IOException.class, () -> ptp.importPhotos(START,
                    START + 1000, LOCAL, () -> true, shot -> {
                        shots.add(shot);
                        now.addAndGet(TimeUnit.MILLISECONDS.toNanos(500));
                    }));
            assertTrue(failure.getMessage(), failure.getMessage().contains("断开"));
            assertEquals(1, shots.size());
            assertFalse(ptp.canImport());
        });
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

    private static void nextShot(Socket cmd, int id, String date) throws IOException {
        request(cmd, id, 0x941c);
        data(cmd, id, buf().putInt(1).putShort((short) 0x4002).putShort((short) 1).putInt(101));
        request(cmd, id + 1, 0x1008, 101);
        data(cmd, id + 1, photo("DSC_0101.JPG", date));
    }

    private static void assertEventTimeOnly(NikonPtp ptp) throws IOException {
        assertTrue(ptp.canSync());
        List<NikonPtp.Shot> shots = new ArrayList<>();
        ptp.poll(shots::add);
        assertEquals(1, shots.size());
        assertEquals("DSC_0101.JPG", shots.get(0).filename);
        assertTrue(shots.get(0).receivedMs > 0);
        assertEquals(0, shots.get(0).capturedMs);
    }

    @Test public void mismatchedReadbackPreservesShotNotifications() throws Exception {
        simulate("Z FC", (cmd, event) -> {
            clockDesc(cmd, true);
            initialQueue(cmd);
            nextShot(cmd, 6, setClock(cmd, false));
        }, ptp -> {
            ptp.open();
            assertTrue(assertThrows(NikonPtp.ClockRejected.class, ptp::syncClock).getMessage().contains("回读"));
            assertEventTimeOnly(ptp);
        });
    }

    @Test public void rejectedClockRetryClearsPreviousTrustAndKeepsPolling() throws Exception {
        for (int reason : new int[]{0x2019, 0x200f, 0x201c}) {
            simulate("Z fc", (cmd, event) -> {
                clockDesc(cmd, true);
                initialQueue(cmd);
                String date = setClock(cmd, true);
                takeClockWrite(cmd, 6);
                status(cmd, 6, reason);
                nextShot(cmd, 7, date);
            }, ptp -> {
                ptp.open();
                ptp.syncClock();
                assertThrows(NikonPtp.ClockRejected.class, ptp::syncClock);
                assertEventTimeOnly(ptp);
            });
        }
    }

    @Test public void refusedReadbackKeepsPollingWithoutClockTrust() throws Exception {
        simulate("Z fc", (cmd, event) -> {
            clockDesc(cmd, true);
            initialQueue(cmd);
            String date = takeClockWrite(cmd, 4);
            status(cmd, 4, 0x2001);
            request(cmd, 5, 0x1015, 0x5011);
            status(cmd, 5, 0x2005);
            nextShot(cmd, 6, date);
        }, ptp -> {
            ptp.open();
            assertThrows(NikonPtp.ClockRejected.class, ptp::syncClock);
            assertEventTimeOnly(ptp);
        });
    }

    @Test public void brokenClockTransactionsAreNotRecoverableRejections() throws Exception {
        for (int scenario = 0; scenario < 6; scenario++) {
            final int failure = scenario;
            simulate("Z fc", (cmd, event) -> {
                clockDesc(cmd, true);
                initialQueue(cmd);
                takeClockWrite(cmd, 4);
                status(cmd, 4, 0x2001);
                request(cmd, 5, 0x1015, 0x5011);
                switch (failure) {
                    case 0: cmd.shutdownOutput(); break;
                    case 1: status(cmd, 99, 0x2019); break;
                    case 2: status(cmd, 5, 0x2003); break;
                    case 3: data(cmd, 5, buf().put((byte) 18).putShort((short) 0)); break;
                    case 4: packet(cmd, 7, buf().putShort((short) 0x2019).putInt(5).put((byte) 1)); break;
                    case 5:
                        packet(cmd, 9, buf().putInt(5).putLong(32));
                        status(cmd, 5, 0x2019);
                        break;
                }
            }, ptp -> {
                ptp.open();
                IOException problem = assertThrows(IOException.class, ptp::syncClock);
                assertFalse("failure " + failure, problem instanceof NikonPtp.ClockRejected);
                if (failure == 0) assertFalse(ptp.canSync());
            });
        }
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

    private static final long START = Instant.parse("2025-01-02T00:00:00Z").toEpochMilli();
    private static final ZoneId LOCAL = ZoneOffset.ofHours(8);

    private static void listCard(Socket cmd, int... handles) throws IOException {
        clockDesc(cmd, false);
        initialQueue(cmd);
        request(cmd, 4, 0x1007, -1, 0, 0);
        ByteBuffer list = buf().putInt(handles.length);
        for (int handle : handles) list.putInt(handle);
        data(cmd, 4, list);
    }

    @Test public void importUsesCaptureTimeOnlyAndDoesNotConsumeLiveEvent() throws Exception {
        simulate("Zfc", true, (cmd, event) -> {
            listCard(cmd, 88, 101, 102, 103, 104, 105, 106, 107, 108, 109);
            String[] names = {"A.NEF", "B.JPG", "A.JPG", "C.JPEG", "OLD.NEF", "LATE.JPG",
                    "BAD.JPG", "VIDEO.MOV", "UNTIMED.NEF"};
            String[] dates = {"20250102T080000", "20250102T080000.100", "20250102T080000.0",
                    "20250102T000001Z", "20250102T075959", "20250102T080001.001",
                    "20250230T080000", "20250102T080000", ""};
            for (int i = 0; i < names.length; i++) {
                request(cmd, 5 + i, 0x1008, i == 0 ? 88 : 100 + i);
                data(cmd, 5 + i, photo(names[i], dates[i]));
            }
            request(cmd, 14, 0x1008, 109);
            status(cmd, 14, 0x2009); // Removed on camera since listing.
            request(cmd, 15, 0x941c);
            data(cmd, 15, buf().putInt(1).putShort((short) 0x4002).putShort((short) 1).putInt(101));
            request(cmd, 16, 0x1008, 101);
            data(cmd, 16, photo("B.JPG", "20250102T080000.100"));
        }, ptp -> {
            ptp.open();
            assertTrue(ptp.canImport());
            assertFalse(ptp.canSync());
            List<NikonPtp.Shot> shots = new ArrayList<>();
            ptp.importPhotos(START, START + 1000, LOCAL, () -> true, shots::add);
            assertEquals(3, shots.size());
            assertEquals(88, shots.get(0).handle);
            assertEquals(START, shots.get(0).capturedMs);
            assertEquals(START + 100, shots.get(1).capturedMs);
            assertEquals(START + 1000, shots.get(2).capturedMs);
            for (NikonPtp.Shot shot : shots) assertEquals(0, shot.receivedMs);
            ptp.poll(shots::add);
            assertEquals(4, shots.size());
            assertEquals("B.JPG", shots.get(3).filename);
            assertTrue(shots.get(3).receivedMs > 0);
            assertEquals(0, shots.get(3).capturedMs);
        });
    }

    @Test public void importRejectsUnsupportedAndUnavailableClocks() throws Exception {
        simulate("Zfc", (cmd, event) -> {
            clockDesc(cmd, true);
            initialQueue(cmd);
        }, ptp -> {
            ptp.open();
            assertFalse(ptp.canImport());
            assertThrows(IOException.class, () -> ptp.importPhotos(START, START + 1000, LOCAL,
                    () -> true, shot -> fail("unsupported")));
        });
        simulate("Zfc", true, (cmd, event) -> {
            listCard(cmd, 41);
            request(cmd, 5, 0x1008, 41);
            data(cmd, 5, photo("DSC_0111.JPG", ""));
        }, ptp -> {
            ptp.open();
            assertThrows(IOException.class, () -> ptp.importPhotos(START + 100, START, LOCAL,
                    () -> true, shot -> fail("bad interval")));
            IOException failure = assertThrows(IOException.class, () -> ptp.importPhotos(START,
                    START + 1000, LOCAL, () -> true, shot -> fail("missing capture time")));
            assertTrue(failure.getMessage().contains("拍摄时间"));
        });
    }

    @Test public void importChecksListBoundsAndReportsCameraErrors() throws Exception {
        simulate("Zfc", true, (cmd, event) -> {
            clockDesc(cmd, false);
            initialQueue(cmd);
            request(cmd, 4, 0x1007, -1, 0, 0);
            data(cmd, 4, buf().putInt(999999).putInt(70));
            request(cmd, 5, 0x1007, -1, 0, 0);
            status(cmd, 5, 0x2019);
        }, ptp -> {
            ptp.open();
            assertThrows(IOException.class, () -> ptp.importPhotos(START, START + 1000, LOCAL,
                    () -> true, shot -> fail("truncated array")));
            IOException busy = assertThrows(IOException.class, () -> ptp.importPhotos(START,
                    START + 1000, LOCAL, () -> true, shot -> fail("busy")));
            assertTrue(busy.getMessage().contains("正忙"));
        });
    }

    @Test public void importLargeListingServicesProbesAndStopsAtTransactionBoundary() throws Exception {
        simulate("Zfc", true, (cmd, event) -> {
            clockDesc(cmd, false);
            initialQueue(cmd);
            request(cmd, 4, 0x1007, -1, 0, 0);
            packet(event, 13, buf());
            int count = 300000;
            packet(cmd, 9, buf().putInt(4).putLong(4L + count * 4L));
            packet(cmd, 10, buf().putInt(4).putInt(count));
            for (int i = 0; i < count; i += 10000) {
                ByteBuffer piece = ByteBuffer.allocate(40004).order(ByteOrder.LITTLE_ENDIAN).putInt(4);
                for (int j = 1; j <= 10000; j++) piece.putInt(i + j);
                packet(cmd, i + 10000 == count ? 12 : 10, piece);
            }
            status(cmd, 4, 0x2001);
            request(cmd, 5, 0x1008, 1);
            data(cmd, 5, photo("A.NEF", "20250102T080000"));
            take(event, 14);
            request(cmd, 6, 0x941c);
            data(cmd, 6, buf().putInt(0));
        }, ptp -> {
            ptp.open();
            List<NikonPtp.Shot> shots = new ArrayList<>();
            IOException cancelled = assertThrows(IOException.class, () -> ptp.importPhotos(START,
                    START + 1000, LOCAL, shots::isEmpty, shots::add));
            assertTrue(cancelled.getMessage().contains("取消"));
            assertEquals(1, shots.size());
            ptp.poll(shot -> fail("history leaked into event stream"));
        });
    }
}
