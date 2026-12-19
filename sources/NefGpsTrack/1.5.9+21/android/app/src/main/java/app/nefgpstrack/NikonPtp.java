package app.nefgpstrack;

import java.io.Closeable;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.PushbackInputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.ResolverStyle;
import java.time.temporal.ChronoField;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * CIPA DC-X005 PTP/IP. Reads capabilities, events and still-image metadata.
 * The sole write is DateTime following an explicit syncClock request.
 * Open, poll, import and sync run on one worker. Close may interrupt a blocked read.
 */
final class NikonPtp implements Closeable {
    static final class Shot {
        final String filename;
        final long receivedMs, capturedMs, handle;

        Shot(String filename, long receivedMs, long capturedMs, long handle) {
            this.filename = filename;
            this.receivedMs = receivedMs;
            this.capturedMs = capturedMs;
            this.handle = handle;
        }
    }

    private static final int DEVICE_INFO = 0x1001, OPEN_SESSION = 0x1002;
    private static final int OBJECT_HANDLES = 0x1007, OBJECT_INFO = 0x1008;
    private static final int PROP_DESC = 0x1014, PROP_READ = 0x1015, PROP_WRITE = 0x1016;
    private static final int DATE_TIME = 0x5011, OBJECT_ADDED = 0x4002;
    private static final int GET_EVENT_EX = 0x941c, GET_EVENT = 0x90c7;
    private static final int OK = 0x2001, BUSY = 0x2019, INVALID_HANDLE = 0x2009;
    private static final int MAX_BYTES = 1024 * 1024;
    private static final int MAX_HANDLE_BYTES = 4 * MAX_BYTES;
    private static final long HEARTBEAT_NS = 2_000_000_000L;
    private static final long EVENT_CHECK_NS = 250_000_000L;
    private static final DateTimeFormatter SECONDS =
            DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss", Locale.ROOT);
    private static final DateTimeFormatter CAPTURE_TIME = new DateTimeFormatterBuilder()
            .append(SECONDS).optionalStart().appendFraction(ChronoField.NANO_OF_SECOND, 1, 9, true)
            .optionalEnd().toFormatter(Locale.ROOT).withResolverStyle(ResolverStyle.STRICT);

    private final Socket command, event;
    private final UUID clientId;
    private final LongSupplier nanos;
    private final Set<Integer> operations = new HashSet<>();
    private final LinkedHashMap<Integer, Long> pending = new LinkedHashMap<>();
    private final LinkedHashSet<Integer> seen = new LinkedHashSet<>();
    private final LinkedHashSet<String> exposures = new LinkedHashSet<>();
    private int transaction, nikonEvents;
    private boolean writable, fractional;
    private ZoneId verifiedZone;
    private long lastEventNs, lastEventCheckNs, lastReplyNs;
    private volatile boolean session;
    private java.util.function.LongConsumer candidate;
    void onCandidate(java.util.function.LongConsumer value){candidate=value;}

    NikonPtp(Socket command, Socket event, UUID clientId) {
        this(command, event, clientId, System::nanoTime);
    }

    NikonPtp(Socket command, Socket event, UUID clientId, LongSupplier nanos) {
        this.command = command;
        this.event = event;
        this.clientId = clientId;
        this.nanos = nanos;
    }

    String open() throws IOException {
        try {
            byte[] name = "Tuji\0".getBytes(StandardCharsets.UTF_16LE);
            ByteBuffer hello = buffer(20 + name.length);
            hello.putLong(clientId.getMostSignificantBits()).putLong(clientId.getLeastSignificantBits())
                    .put(name).putInt(0x10000);
            send(command, 1, hello);
            ByteBuffer ack = handshake(command, 2);
            require(ack.remaining() >= 26);
            if (!event.isConnected()) event.connect(command.getRemoteSocketAddress(), 4000);
            send(event, 3, buffer(4).putInt(ack.getInt()));
            handshake(event, 4);
            lastEventNs = nanos.getAsLong();
            lastEventCheckNs = lastEventNs - EVENT_CHECK_NS;
            operation(OPEN_SESSION, null, 1); // OpenSession is transaction 0.
            ByteBuffer info = operation(DEVICE_INFO, null);
            skip(info, 8);
            string(info); // VendorExtensionDesc
            skip(info, 2);
            operations.addAll(list(info));
            list(info); // EventsSupported can omit events sent via Nikon's own queue.
            Set<Integer> properties = list(info);
            list(info);
            list(info);
            String maker = string(info).trim().toUpperCase(Locale.ROOT);
            String model = string(info).trim();
            String compact = model.replace(" ", "").toUpperCase(Locale.ROOT);
            if (!(maker.equals("NIKON") || maker.equals("NIKON CORPORATION"))
                    || !(compact.equals("NIKONZFC") || compact.equals("ZFC"))) {
                throw new IOException("设备不是尼康Z fc，请检查所连的相机热点");
            }
            if (!operations.contains(OBJECT_INFO)) throw new IOException("相机未提供照片信息接口");
            nikonEvents = operations.contains(GET_EVENT_EX) ? GET_EVENT_EX
                    : operations.contains(GET_EVENT) ? GET_EVENT : 0;
            if (properties.contains(DATE_TIME) && operations.contains(PROP_DESC)) {
                try {
                    ByteBuffer desc = operation(PROP_DESC, null, DATE_TIME);
                    require(word(desc) == DATE_TIME && word(desc) == 0xffff && desc.hasRemaining());
                    boolean changeable = desc.get() == 1;
                    string(desc); // FactoryDefaultValue
                    String current = string(desc);
                    fractional = current.contains(".");
                    ZoneId zone = ZoneId.systemDefault();
                    if (closeToNow(parseTime(current, zone))) verifiedZone = zone;
                    writable = changeable && operations.contains(PROP_READ) && operations.contains(PROP_WRITE);
                } catch (Response rejected) {
                    // Some cameras expose metadata but not writable clock properties.
                    writable = false;
                }
            }
            // Establish a new-event boundary before advertising the connection.
            // Remember stale handles to suppress a later copy from the other channel.
            pullEvents();
            drainEvents();
            pending.clear();
            session = true;
            return model;
        } catch (IOException problem) {
            close();
            throw describe(problem);
        }
    }

    boolean canSync() {
        return session && writable;
    }

    boolean canImport() {
        return session && operations.contains(OBJECT_HANDLES) && operations.contains(OBJECT_INFO);
    }

    // User confirms that the historical camera clock matched the route's zone.
    // A clock read today cannot establish that fact for earlier photographs.
    void importPhotos(long start, long end, ZoneId zone, BooleanSupplier stillActive,
                      Consumer<Shot> consumer) throws IOException {
        if (!canImport()) throw new IOException("相机未开放照片清单，请检查Wi-Fi连接");
        if (zone == null || start <= 0 || end < start) throw new IOException("路径时间范围或时区无效");
        try {
            checkImport(stillActive);
            // All storage IDs, all formats and all parent folders. The camera returns
            // a single uint32 array. Walk it in place, without boxing every handle.
            ByteBuffer handles = operation(OBJECT_HANDLES, null, -1, 0, 0);
            int count = integer(handles);
            require(count >= 0 && handles.remaining() % 4 == 0 && count == handles.remaining() / 4);
            Set<String> imported = new HashSet<>();
            boolean foundPhoto = false, foundTimestamp = false;
            long nextCheck = System.nanoTime() + 1_000_000_000L;
            for (int i = 0; i < count; i++) {
                checkImport(stillActive);
                // Keep the event channel responsive while the normal poll loop is
                // paused. Only genuine events enter the live queue, never card rows.
                drainEvents();
                if (System.nanoTime() >= nextCheck) {
                    try { pullEvents(); }
                    catch (Response e) { if (e.code != BUSY) throw e; }
                    nextCheck = System.nanoTime() + 1_000_000_000L;
                }
                int handle = integer(handles);
                if (handle == 0 || handle == -1) continue;
                ByteBuffer info;
                try { info = operation(OBJECT_INFO, null, handle); }
                catch (Response e) {
                    if (e.code == INVALID_HANDLE) continue; // Removed since the listing.
                    throw e;
                }
                Photo photo = metadata(info);
                if (photo == null) continue;
                foundPhoto = true;
                long capture = parseTime(photo.date, zone);
                if (capture <= 0) continue;
                foundTimestamp = true;
                if (capture < start || capture > end) continue;
                if (!imported.add(photo.stem + "/" + capture / 1000)) continue;
                checkImport(stillActive);
                consumer.accept(new Shot(photo.filename, 0, capture, Integer.toUnsignedLong(handle)));
            }
            checkImport(stillActive);
            drainEvents();
            if (foundPhoto && !foundTimestamp) throw new IOException("相机未提供可用的照片拍摄时间，无法补录");
        } catch (IOException problem) {
            throw describe(problem);
        }
    }

    private void checkImport(BooleanSupplier stillActive) throws IOException {
        if (!session || Thread.currentThread().isInterrupted() || !stillActive.getAsBoolean()) {
            throw new IOException("相机补录已取消");
        }
    }

    /** The clock operation was declined or could not be confirmed on a live session. */
    static final class ClockRejected extends IOException {
        ClockRejected(String message) { super(message); }
        ClockRejected(Response response) { super(response.getMessage(), response); }
    }

    void syncClock() throws IOException {
        verifiedZone = null;
        if (!session) throw new IOException("相机尚未连接");
        if (!writable) throw new ClockRejected("当前相机连接不支持写入时钟");
        try {
            ZoneId zone = ZoneId.systemDefault();
            String now = SECONDS.format(Instant.now().atZone(zone)) + (fractional ? ".0" : "");
            byte[] text = (now + "\0").getBytes(StandardCharsets.UTF_16LE);
            operation(PROP_WRITE, buffer(1 + text.length).put((byte) (now.length() + 1)).put(text).array(), DATE_TIME);
            ByteBuffer reply = operation(PROP_READ, null, DATE_TIME);
            String actual = string(reply);
            require(!reply.hasRemaining());
            if (!closeToNow(parseTime(actual, zone))) throw new ClockRejected("相机时钟回读不一致，未确认同步");
            verifiedZone = zone;
        } catch (Response response) {
            // A valid property denial leaves the event channel usable. Session
            // loss, transaction errors and malformed packets must still fail.
            switch (response.code) {
                case 0x2002: // GeneralError
                case 0x2005: // OperationNotSupported
                case 0x200a: // DevicePropNotSupported
                case 0x200f: // AccessDenied
                case BUSY:
                case 0x201b: // InvalidDevicePropFormat
                case 0x201c: // InvalidDevicePropValue
                case 0x201d: // InvalidParameter
                    throw new ClockRejected(response);
                default:
                    throw response;
            }
        } catch (IOException problem) {
            throw describe(problem);
        }
    }

    private static boolean closeToNow(long value) {
        return Math.abs(System.currentTimeMillis() - value) <= 2000;
    }

    static long parseTime(String text, ZoneId zone) {
        if (zone == null) return 0;
        boolean utc = text.endsWith("Z");
        try {
            LocalDateTime dt = LocalDateTime.parse(utc ? text.substring(0, text.length() - 1) : text, CAPTURE_TIME);
            if (utc) return dt.toInstant(ZoneOffset.UTC).toEpochMilli();
            if (zone.getRules().getValidOffsets(dt).size() != 1) return 0;
            return dt.atZone(zone).toInstant().toEpochMilli();
        } catch (DateTimeException invalid) {
            return 0;
        }
    }

    void poll(Consumer<Shot> callback) throws IOException {
        if (!session) throw new IOException("相机尚未连接");
        try {
            drainEvents();
            try {
                pullEvents();
                if (nikonEvents == 0 && pending.isEmpty()) checkIdleCommand();
            }
            catch (Response e) {
                if (e.code == BUSY) return;
                throw e;
            }
            long start = System.nanoTime();
            int count = Math.min(pending.size(), 32);
            while (count-- > 0 && System.nanoTime() - start < 300_000_000L) {
                int handle = pending.keySet().iterator().next();
                long received = pending.remove(handle);
                try {
                    Shot shot = photo(operation(OBJECT_INFO, null, handle), handle, received);
                    if (shot != null) callback.accept(shot);
                } catch (Response e) {
                    if (e.code != BUSY && e.code != INVALID_HANDLE) throw e;
                    // Card may still be writing. Rotate the queue so bursts keep moving.
                    if (System.currentTimeMillis() - received < 15_000) pending.put(handle, received);
                }
            }
        } catch (IOException problem) {
            throw describe(problem);
        }
    }

    private void pullEvents() throws IOException {
        while (nikonEvents != 0) {
            try {
                decodeEvents(operation(nikonEvents, null), nikonEvents == GET_EVENT_EX);
                return;
            } catch (Response e) {
                if (e.code != 0x2005) throw e; // OperationNotSupported
                nikonEvents = nikonEvents == GET_EVENT_EX && operations.contains(GET_EVENT) ? GET_EVENT : 0;
            }
        }
    }

    // Cameras without Nikon's event queue may have no commands to run between
    // shots. Event traffic alone cannot tell us whether the command path works.
    private void checkIdleCommand() throws IOException {
        for (int n = 0; n < 8; n++) {
            ByteBuffer packet = waiting(command, n == 0);
            if (packet == null) break;
            int type = packet.getInt();
            if (type == 13) send(command, 14, buffer(0));
            else require(type == 14);
        }
        if (nanos.getAsLong() - lastReplyNs >= HEARTBEAT_NS) {
            // DeviceInfo already succeeded on this session. A Busy response also
            // confirms the camera is reachable and is handled by poll().
            operation(DEVICE_INFO, null);
        }
    }

    private void drainEvents() throws IOException {
        long check = nanos.getAsLong();
        // Import can call this once per object or data chunk. Throttle only the
        // idle read, never handling of bytes which are already queued.
        boolean checkEof = session && check - lastEventCheckNs >= EVENT_CHECK_NS;
        if (checkEof) lastEventCheckNs = check;
        for (int n = 0; n < 128; n++) {
            ByteBuffer packet = waiting(event, checkEof && n == 0);
            if (packet == null) break;
            int type = packet.getInt();
            lastEventNs = nanos.getAsLong();
            if (type == 13) send(event, 14, buffer(0));
            else if (type == 8) {
                int code = word(packet);
                skip(packet, 4); // transaction
                if (code == OBJECT_ADDED) enqueue(integer(packet));
            } else require(type == 14);
        }
        long now = nanos.getAsLong();
        // Some cameras never answer event probes but keep returning commands.
        // Retain the keepalive without treating a missing Pong as a disconnect.
        if (now - lastEventNs >= 15_000_000_000L) {
            send(event, 13, buffer(0));
            lastEventNs = now;
        }
    }

    private void decodeEvents(ByteBuffer data, boolean extended) throws IOException {
        int count = word(data);
        if (extended && count > 0) skip(data, 2);
        for (int i = 0; i < count; i++) {
            int code = word(data);
            int params = extended ? word(data) : 1;
            require(params <= 5);
            if (code == OBJECT_ADDED && params > 0) {
                enqueue(integer(data));
                params--;
            }
            skip(data, 4 * params);
        }
    }

    private void enqueue(int handle) throws IOException {
        if (handle == 0 || handle == -1 || pending.containsKey(handle) || !remember(seen, handle)) return;
        if (pending.size() >= 4096) throw new IOException("相机事件积压，请稍后重新连接");
        long received=System.currentTimeMillis();
        pending.put(handle,received);
        if(session && candidate!=null)candidate.accept(received);
    }

    private static <T> boolean remember(LinkedHashSet<T> set, T key) {
        boolean unique = set.add(key);
        if (set.size() > 4096) set.remove(set.iterator().next());
        return unique;
    }

    private Shot photo(ByteBuffer info, int handle, long received) throws IOException {
        Photo photo = metadata(info);
        if (photo == null || !remember(exposures, photo.stem + "/" + photo.date)) return null;
        long capture = parseTime(photo.date, verifiedZone);
        return new Shot(photo.filename, received, capture, Integer.toUnsignedLong(handle));
    }

    private static final class Photo {
        final String filename, date, stem;

        Photo(String filename, String date, String stem) {
            this.filename = filename;
            this.date = date;
            this.stem = stem;
        }
    }

    private static Photo metadata(ByteBuffer info) throws IOException {
        int storage = integer(info);
        int format = word(info);
        if (format == 0x3001) return null; // directory
        skip(info, 32);
        int parent = integer(info);
        skip(info, 10);
        String name = string(info);
        if (name.contains("/") || name.contains("\\") || name.contains("\0")) return null;
        String upper = name.toUpperCase(Locale.ROOT);
        if (!upper.endsWith(".NEF") && !upper.endsWith(".JPG") && !upper.endsWith(".JPEG")) return null;
        String date = info.hasRemaining() ? string(info) : "";
        return new Photo(name, date, storage + "/" + parent + "/" + upper.substring(0, upper.lastIndexOf('.')));
    }

    private ByteBuffer operation(int code, byte[] upload, int... parameters) throws IOException {
        int id = transaction++;
        ByteBuffer request = buffer(10 + 4 * parameters.length);
        request.putInt(upload == null ? 1 : 2).putShort((short) code).putInt(id);
        for (int value : parameters) request.putInt(value);
        send(command, 6, request);
        if (upload != null) {
            send(command, 9, buffer(12).putInt(id).putLong(upload.length));
            send(command, 12, buffer(4 + upload.length).putInt(id).put(upload));
        }
        ByteBuffer data = null;
        boolean ended = false;
        int limit = code == OBJECT_HANDLES ? MAX_HANDLE_BYTES : MAX_BYTES;
        long progress = nanos.getAsLong();
        for (int n = 0; n < 4096; n++) {
            if (code == OBJECT_HANDLES) drainEvents();
            ByteBuffer packet = receive(command, limit);
            int type = packet.getInt();
            if (type == 7) {
                int response = word(packet);
                require(integer(packet) == id);
                require(packet.remaining() <= 20 && packet.remaining() % 4 == 0);
                require(data == null || ended);
                lastReplyNs = nanos.getAsLong();
                if (response != OK) throw new Response(response);
                return data == null ? buffer(0) : data;
            }
            if (type == 13 || type == 14) {
                if (type == 13) send(command, 14, buffer(0));
                // Repeated control packets must not hold a transaction open forever.
                if (nanos.getAsLong() - progress >= 8_000_000_000L) throw new SocketTimeoutException();
                continue;
            }
            progress = nanos.getAsLong();
            require(integer(packet) == id && !ended);
            if (type == 9) {
                require(upload == null && data == null && packet.remaining() == 8);
                long size = packet.getLong();
                if (code == OBJECT_HANDLES && size > limit) {
                    throw new IOException("相机照片清单过大，请在电脑端补录照片");
                }
                require(size >= 0 && size <= limit);
                data = buffer((int) size);
            } else {
                require((type == 10 || type == 12) && data != null && packet.remaining() <= data.remaining());
                data.put(packet);
                if (type == 12) {
                    require(!data.hasRemaining());
                    data.flip();
                    ended = true;
                }
            }
        }
        throw new IOException("相机数据包过多");
    }

    private static ByteBuffer handshake(Socket socket, int expected) throws IOException {
        ByteBuffer reply = receive(socket);
        int type = reply.getInt();
        if (type == 5) throw new IOException("相机拒绝连接，请在机身确认并断开其他客户端");
        if (type != expected) throw new IOException("相机未接受PTP/IP握手，请检查连接模式");
        return reply;
    }

    private static void send(Socket socket, int type, ByteBuffer payload) throws IOException {
        int size = 8 + payload.position();
        socket.getOutputStream().write(buffer(size).putInt(size).putInt(type)
                .put(payload.array(), 0, payload.position()).array());
    }

    private static ByteBuffer receive(Socket socket) throws IOException {
        return receive(socket, MAX_BYTES);
    }

    private static ByteBuffer receive(Socket socket, int limit) throws IOException {
        return receive(socket.getInputStream(), limit);
    }

    private static ByteBuffer waiting(Socket socket, boolean checkEof) throws IOException {
        InputStream input = socket.getInputStream();
        if (input.available() > 0) return receive(input, MAX_BYTES);
        if (!checkEof) return null;
        // available()==0 also describes a closed peer. Only the first idle byte
        // gets a short timeout. A fragmented header or payload uses the normal
        // socket timeout and must never be discarded as an empty poll.
        int timeout = socket.getSoTimeout();
        int first;
        socket.setSoTimeout(2);
        try { first = input.read(); }
        catch (SocketTimeoutException noData) { return null; }
        finally { socket.setSoTimeout(timeout); }
        if (first < 0) throw new EOFException();
        PushbackInputStream intact = new PushbackInputStream(input);
        intact.unread(first);
        return receive(intact, MAX_BYTES);
    }

    private static ByteBuffer receive(InputStream input, int limit) throws IOException {
        DataInputStream stream = new DataInputStream(input);
        int length = Integer.reverseBytes(stream.readInt());
        require(length >= 8 && length <= limit + 12);
        ByteBuffer packet = buffer(length - 4);
        stream.readFully(packet.array());
        return packet;
    }

    private static ByteBuffer buffer(int size) {
        return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
    }

    private static void require(boolean valid) throws IOException {
        if (!valid) throw new IOException("相机返回的PTP/IP数据不完整或格式不符");
    }

    private static void skip(ByteBuffer data, int size) throws IOException {
        require(size >= 0 && data.remaining() >= size);
        data.position(data.position() + size);
    }

    private static int word(ByteBuffer data) throws IOException {
        require(data.remaining() >= 2);
        return data.getShort() & 0xffff;
    }

    private static int integer(ByteBuffer data) throws IOException {
        require(data.remaining() >= 4);
        return data.getInt();
    }

    private static Set<Integer> list(ByteBuffer data) throws IOException {
        int count = integer(data);
        require(count >= 0 && count <= data.remaining() / 2);
        Set<Integer> result = new HashSet<>();
        for (int i = 0; i < count; i++) result.add(word(data));
        return result;
    }

    private static String string(ByteBuffer data) throws IOException {
        require(data.hasRemaining());
        int units = data.get() & 255;
        if (units == 0) return "";
        int bytes = (units - 1) * 2;
        require(data.remaining() >= bytes + 2);
        String value = new String(data.array(), data.position(), bytes, StandardCharsets.UTF_16LE);
        skip(data, bytes);
        require(word(data) == 0);
        return value;
    }

    private static final class Response extends IOException {
        final int code;

        Response(int code) {
            super(code == BUSY ? "相机正忙，请稍后重试" : "相机拒绝操作（0x" + Integer.toHexString(code) + "）");
            this.code = code;
        }
    }

    private IOException describe(IOException problem) {
        if (problem instanceof SocketTimeoutException || problem instanceof java.net.SocketException
                || problem instanceof EOFException) close();
        if (problem instanceof SocketTimeoutException) return new IOException("相机连接超时，请检查热点和机身状态", problem);
        if (problem instanceof java.net.SocketException || problem instanceof EOFException) {
            return new IOException("相机连接已断开", problem);
        }
        return problem;
    }

    @Override public void close() {
        session = false;
        try { event.close(); } catch (IOException ignored) {}
        try { command.close(); } catch (IOException ignored) {}
    }
}
