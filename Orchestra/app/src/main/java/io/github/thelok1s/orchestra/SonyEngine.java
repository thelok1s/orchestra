package io.github.thelok1s.orchestra;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothSocket;
import android.os.SystemClock;
import android.util.Log;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/** Sony MDR v2 over Classic RFCOMM. One reader per connection handles replies and notifications. */
final class SonyEngine implements ControlEngine {
    static final String FRAMING = "sony_mdrv2";
    private static final long RESPONSE_TIMEOUT_MS = 1600;
    private static final long MODE_CONFIRMATION_TIMEOUT_MS = 2500;
    private static final long PARAM_CONFIRMATION_TIMEOUT_MS = 1500;
    private static final long HANDSHAKE_TIMEOUT_MS = 3000;
    private static final long IDLE_CLOSE_MS = 8000;
    private static final Map<String, Session> SESSIONS = new ConcurrentHashMap<>();
    private static final ScheduledExecutorService EVENTS =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "sony-mdr-events");
                t.setDaemon(true);
                return t;
            });

    static {
        EVENTS.scheduleWithFixedDelay(SonyEngine::closeIdleSessions,
                IDLE_CLOSE_MS, IDLE_CLOSE_MS, TimeUnit.MILLISECONDS);
    }

    @Override public String readMode(BluetoothAdapter adapter, String mac, DeviceDef def,
                                     DeviceDef.Func func) {
        if (isMode(func)) {
            return withSession(adapter, mac, def, func, null, connection -> {
                SonyMdrCodec.ModeReport report = readModeReport(connection);
                String mode = report.mode();
                return func.indexOfOption(mode) >= 0 ? mode : null;
            });
        }
        if (!isParam(func)) return null;
        return withSession(adapter, mac, def, func, null, connection -> {
            String option = optionFor(func, readParamValue(connection, func));
            return option != null && func.indexOfOption(option) >= 0 ? option : null;
        });
    }

    @Override public boolean applyMode(BluetoothAdapter adapter, String mac, DeviceDef def,
                                       DeviceDef.Func func, String option) {
        if (func == null || func.indexOfOption(option) < 0) return false;
        if (isMode(func)) {
            if (!hexEquals("6819", func.setCommand)) return false;
            return withSession(adapter, mac, def, func, false,
                    connection -> setMode(connection, option, MODE_CONFIRMATION_TIMEOUT_MS));
        }
        int value = parseByte(func.optionValues.get(option));
        if (!isWritableParam(func) || value < 0) return false;
        return withSession(adapter, mac, def, func, false,
                connection -> writeParam(connection, func, value, PARAM_CONFIRMATION_TIMEOUT_MS));
    }

    @Override public boolean applyToggle(BluetoothAdapter adapter, String mac, DeviceDef def,
                                         DeviceDef.Func func, boolean on) {
        int value = func != null ? parseByte(func.stateValues.get(on ? "on" : "off")) : -1;
        if (!isWritableParam(func) || value < 0) return false;
        return withSession(adapter, mac, def, func, false,
                connection -> writeParam(connection, func, value, PARAM_CONFIRMATION_TIMEOUT_MS));
    }

    @Override public Boolean readToggle(BluetoothAdapter adapter, String mac, DeviceDef def,
                                        DeviceDef.Func func) {
        if (!isParam(func)) return null;
        return withSession(adapter, mac, def, func, null, connection -> {
            String state = optionFor(func, readParamValue(connection, func));
            if ("on".equals(state)) return Boolean.TRUE;
            if ("off".equals(state)) return Boolean.FALSE;
            return null;
        });
    }

    @Override public boolean applyLevel(BluetoothAdapter adapter, String mac, DeviceDef def,
                                        DeviceDef.Func func, int value) {
        if (!isWritableParam(func)) return false;
        int clamped = Math.max(func.min, Math.min(func.max, value));
        return withSession(adapter, mac, def, func, false,
                connection -> writeParam(connection, func, clamped, PARAM_CONFIRMATION_TIMEOUT_MS));
    }

    @Override public Integer readLevel(BluetoothAdapter adapter, String mac, DeviceDef def,
                                       DeviceDef.Func func) {
        if (!isParam(func)) return null;
        return withSession(adapter, mac, def, func, null,
                connection -> readParamValue(connection, func));
    }

    /** True for a function described by a GET command and its reply prefix. */
    static boolean isParam(DeviceDef.Func func) {
        return func != null && func.readCommand != null && func.responseCommand != null
                && HexUtil.unhex(func.readCommand).length >= 2
                && HexUtil.unhex(func.responseCommand).length >= 2;
    }

    private static boolean isWritableParam(DeviceDef.Func func) {
        return isParam(func) && func.setCommand != null
                && HexUtil.unhex(func.setCommand).length >= 2;
    }

    /** Sends the GET and returns the matching reply, which always carries the value byte. */
    static byte[] readParam(Connection connection, DeviceDef.Func func) throws Exception {
        byte[] response = HexUtil.unhex(func.responseCommand);
        return connection.exchange(HexUtil.unhex(func.readCommand),
                payload -> SonyMdrCodec.startsWith(payload, response)
                        && SonyMdrCodec.valueAt(payload, func.stateByteIndex) >= 0);
    }

    static int readParamValue(Connection connection, DeviceDef.Func func) throws Exception {
        return SonyMdrCodec.valueAt(readParam(connection, func), func.stateByteIndex);
    }

    /**
     * Reads the current value, sends the SET (echoing the reply when the manifest has no payload
     * template), waits for the headset's notification, then reads the value back. Returns true only
     * when the read-back matches, so a write the headset ACKs but ignores is reported as failed.
     */
    static boolean writeParam(Connection connection, DeviceDef.Func func, int value,
                              long confirmationTimeoutMs) throws Exception {
        byte[] current = readParam(connection, func);
        if (SonyMdrCodec.valueAt(current, func.stateByteIndex) == value) return true;
        byte[] set = HexUtil.unhex(func.setCommand);
        byte[] command = SonyMdrCodec.paramSet(set, func.payloadTemplate, current,
                func.stateByteIndex, value);
        if (command == null) return false;
        byte[] notification = SonyMdrCodec.notificationFor(set);
        connection.exchangeOptional(command,
                payload -> SonyMdrCodec.startsWith(payload, notification), confirmationTimeoutMs);
        return readParamValue(connection, func) == value;
    }

    private static String optionFor(DeviceDef.Func func, int value) {
        return value < 0 ? null : func.valueMap.get(String.format("%02x", value));
    }

    private static int parseByte(String hex) {
        if (hex == null) return -1;
        byte[] value = HexUtil.unhex(hex);
        return value.length == 1 ? value[0] & 0xff : -1;
    }

    static boolean setMode(Connection connection, String option, long confirmationTimeoutMs)
            throws Exception {
        SonyMdrCodec.ModeReport current = readModeReport(connection);
        if (option.equals(current.mode())) return true;
        byte[] command = current.setModePayload(option);
        if (command == null) return false;
        connection.exchange(command, payload -> {
            if (!hasHeader(payload, SonyMdrCodec.MODE_NOTIFICATION, 0x19)) return false;
            SonyMdrCodec.ModeReport report = SonyMdrCodec.decodeMode(payload);
            return report != null && option.equals(report.mode());
        }, confirmationTimeoutMs);
        return true;
    }

    private static boolean isMode(DeviceDef.Func func) {
        return func != null && func.isMultitoggle() && func.stateByteIndex < 0
                && hexEquals("6619", func.readCommand)
                && hexEquals("6719", func.responseCommand);
    }

    private static SonyMdrCodec.ModeReport readModeReport(Connection connection) throws Exception {
        byte[] reply = connection.exchange(SonyMdrCodec.modeQuery(),
                payload -> hasHeader(payload, SonyMdrCodec.MODE_REPLY, 0x19)
                        && SonyMdrCodec.decodeMode(payload) != null);
        return SonyMdrCodec.decodeMode(reply);
    }

    @Override public String readInfo(BluetoothAdapter adapter, String mac, DeviceDef def,
                                     DeviceDef.Func func) {
        if (func == null) return null;
        if (hexEquals("2200", func.readCommand) && hexEquals("2300", func.responseCommand)) {
            return withSession(adapter, mac, def, func, null, connection -> {
                byte[] reply = connection.exchange(SonyMdrCodec.batteryQuery(),
                        payload -> hasHeader(payload, 0x23, 0)
                                && SonyMdrCodec.decodeBattery(payload) >= 0);
                return SonyMdrCodec.decodeBattery(reply) + "%"
                        + (reply[3] == 1 ? " · Charging" : "");
            });
        }
        int kind;
        if (hexEquals("0401", func.readCommand) && hexEquals("0501", func.responseCommand)) {
            kind = 1;
        } else if (hexEquals("0402", func.readCommand) && hexEquals("0502", func.responseCommand)) {
            kind = 2;
        } else if (isParam(func)) {
            // Read-only status such as the codec: map the value byte through the manifest.
            return withSession(adapter, mac, def, func, null, connection -> {
                int value = readParamValue(connection, func);
                String label = optionFor(func, value);
                return label != null ? label : String.format("0x%02x", value);
            });
        } else {
            return null;
        }
        return withSession(adapter, mac, def, func, null, connection -> {
            byte[] reply = connection.exchange(new byte[]{0x04, (byte) kind},
                    payload -> hasHeader(payload, 0x05, kind)
                            && payload.length > 3 && (payload[2] & 0xff) == payload.length - 3);
            return new String(reply, 3, reply.length - 3, StandardCharsets.UTF_8);
        });
    }

    /** Request/reply bytes for protocol diagnostics (logcat -s Orchestra:D). JVM tests have no Log. */
    private static void trace(String message) {
        try { Log.d(DeviceDef.TAG, "[Sony MDR] " + message); }
        catch (RuntimeException ignored) { }
    }

    /**
     * Unsolicited setting changes (a press of the NC/AMB button, a change made in another app)
     * arrive as NTFY commands, which all end in 9 (0x29, 0x59, 0x69, 0xd9, 0xe9, 0xf9). Alerts
     * (0x99) need an answer and are not setting changes.
     */
    static boolean isSettingNotification(byte[] payload) {
        if (payload.length < 3) return false;
        int command = payload[0] & 0xff;
        if ((command & 0x0f) != 0x09 || command == 0x99) return false;
        return command != SonyMdrCodec.MODE_NOTIFICATION || payload[1] != 0x19
                || SonyMdrCodec.decodeMode(payload) != null;
    }

    private static boolean hasHeader(byte[] payload, int command, int kind) {
        return payload.length >= 2 && (payload[0] & 0xff) == command
                && (payload[1] & 0xff) == kind;
    }

    private static boolean hexEquals(String expected, String value) {
        return value != null && expected.equalsIgnoreCase(value.replace(" ", ""));
    }

    @Override public void registerListener(String mac, String key, Runnable onChange) {
        sessionFor(mac).listeners.put(key, onChange);
    }

    @Override public void unregisterListener(String mac, String key) {
        Session session = SESSIONS.get(mac.toUpperCase(Locale.ROOT));
        if (session != null) session.listeners.remove(key);
    }

    private static Session sessionFor(String mac) {
        return SESSIONS.computeIfAbsent(mac.toUpperCase(Locale.ROOT), Session::new);
    }

    private interface Operation<T> {
        T run(Connection connection) throws Exception;
    }

    private static <T> T withSession(BluetoothAdapter adapter, String mac, DeviceDef def,
                                     DeviceDef.Func func, T failure, Operation<T> operation) {
        DeviceDef.Channel channel = def.channels.get(func.channelId);
        if (adapter == null || mac == null || channel == null || channel.uuid == null
                || !FRAMING.equals(channel.framing)) return failure;
        Session session = sessionFor(mac);
        synchronized (session) {
            try {
                Connection connection = session.connection;
                if (connection == null || connection.isClosed() || !connection.uses(channel)) {
                    session.close();
                    connection = Connection.open(adapter, session, channel);
                    session.connection = connection;
                    connection.exchange(new byte[]{0x00, 0x00},
                            payload -> hasHeader(payload, 0x01, 0) && payload.length >= 6,
                            HANDSHAKE_TIMEOUT_MS);
                }
                return operation.run(connection);
            } catch (Exception e) {
                session.close();
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                Log.w(DeviceDef.TAG, "[Sony MDR] exchange failed for " + session.mac, e);
                return failure;
            } finally {
                session.lastUsed = SystemClock.elapsedRealtime();
            }
        }
    }

    private static void closeIdleSessions() {
        for (Session session : SESSIONS.values()) {
            synchronized (session) {
                if (session.listeners.isEmpty()
                        && SystemClock.elapsedRealtime() - session.lastUsed >= IDLE_CLOSE_MS) {
                    session.close();
                }
            }
        }
    }

    private static final class Session {
        final String mac;
        final Map<String, Runnable> listeners = new ConcurrentHashMap<>();
        Connection connection;
        long lastUsed;

        Session(String mac) { this.mac = mac; }

        void close() {
            if (connection != null) connection.close();
            connection = null;
        }

        void notifyListeners() {
            if (listeners.isEmpty()) return;
            EVENTS.execute(() -> {
                for (Runnable listener : listeners.values()) {
                    try { listener.run(); }
                    catch (RuntimeException e) {
                        Log.w(DeviceDef.TAG, "[Sony MDR] listener failed", e);
                    }
                }
            });
        }
    }

    static final class Connection {
        private final Runnable closeTransport;
        private final InputStream input;
        private final OutputStream output;
        private final Runnable onSettingChanged;
        private final String uuid;
        private final boolean secure;
        private final SonyMdrCodec.Decoder decoder = new SonyMdrCodec.Decoder();
        private boolean closed;
        private int nextSequence;
        private int awaitingAck = -1;
        private Predicate<byte[]> expected;
        private byte[] reply;

        static Connection open(BluetoothAdapter adapter, Session session, DeviceDef.Channel channel)
                throws Exception {
            BluetoothSocket socket = SppTransport.openSocket(adapter, session.mac, channel.uuid,
                    channel.secure);
            try {
                return new Connection(socket.getInputStream(), socket.getOutputStream(),
                        () -> SppTransport.closeSocket(socket), session::notifyListeners,
                        channel.uuid, channel.secure);
            } catch (Exception e) {
                SppTransport.closeSocket(socket);
                throw e;
            }
        }

        Connection(InputStream input, OutputStream output, Runnable closeTransport,
                   Runnable onSettingChanged, String uuid, boolean secure) {
            this.input = input;
            this.output = output;
            this.closeTransport = closeTransport;
            this.onSettingChanged = onSettingChanged;
            this.uuid = uuid;
            this.secure = secure;
            Thread reader = new Thread(this::read, "sony-mdr-reader");
            reader.setDaemon(true);
            reader.start();
        }

        boolean uses(DeviceDef.Channel channel) {
            return secure == channel.secure && uuid.equalsIgnoreCase(channel.uuid);
        }

        synchronized boolean isClosed() { return closed; }

        private void write(byte[] bytes) throws IOException {
            output.write(bytes);
            output.flush();
        }

        byte[] exchange(byte[] request, Predicate<byte[]> match) throws Exception {
            return exchange(request, match, RESPONSE_TIMEOUT_MS);
        }

        synchronized byte[] exchange(byte[] request, Predicate<byte[]> match, long timeoutMs)
                throws Exception {
            return exchange(request, match, timeoutMs, false);
        }

        /**
         * Like {@link #exchange}, but a missing application reply is not an error once the headset
         * has ACKed the frame: returns null instead. Used for SET notifications, which a headset
         * omits when it ignores a value.
         */
        synchronized byte[] exchangeOptional(byte[] request, Predicate<byte[]> match, long timeoutMs)
                throws Exception {
            return exchange(request, match, timeoutMs, true);
        }

        private synchronized byte[] exchange(byte[] request, Predicate<byte[]> match,
                                             long timeoutMs, boolean optional) throws Exception {
            if (closed) throw new EOFException("Sony control socket closed");
            expected = match;
            reply = null;
            try {
                awaitingAck = nextSequence ^ 1;
                trace("TX " + HexUtil.hex(request));
                write(SonyMdrCodec.encode(SonyMdrCodec.DATA_MDR, nextSequence, request));
                long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
                while (reply == null && !closed) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) break;
                    TimeUnit.NANOSECONDS.timedWait(this, remaining);
                }
                if (reply != null) {
                    // A matching application reply also proves receipt if the ACK arrived late.
                    if (awaitingAck >= 0) nextSequence = awaitingAck;
                    return reply;
                }
                if (closed) throw new EOFException("Sony control socket closed");
                // The ACK moved nextSequence on, so the link stays in step without a reply.
                if (optional && awaitingAck < 0) return null;
                throw new IOException("Timed out waiting for Sony MDR reply to command 0x"
                        + Integer.toHexString(request[0] & 0xff));
            } finally {
                awaitingAck = -1;
                expected = null;
                reply = null;
            }
        }

        private void read() {
            try {
                byte[] buffer = new byte[1024];
                int count;
                while ((count = input.read(buffer)) >= 0) {
                    for (SonyMdrCodec.Frame frame : decoder.feed(buffer, count)) receive(frame);
                }
            } catch (IOException e) {
                if (!isClosed()) Log.d(DeviceDef.TAG, "[Sony MDR] receiver disconnected", e);
            } finally {
                close();
            }
        }

        private synchronized void receive(SonyMdrCodec.Frame frame) throws IOException {
            if (closed) return;
            if (frame.type() == SonyMdrCodec.ACK) {
                // The ACK carries the next sequence. Ignore stale ACKs from the previous request.
                if (frame.payload().length == 0 && frame.sequence() == awaitingAck) {
                    nextSequence = frame.sequence();
                    awaitingAck = -1;
                }
                return;
            }
            if (frame.type() == SonyMdrCodec.DATA_MDR || frame.type() == SonyMdrCodec.DATA_MDR_NO2) {
                write(SonyMdrCodec.ack(frame.sequence()));
            }
            if (frame.type() != SonyMdrCodec.DATA_MDR) return;
            byte[] payload = frame.payload();
            trace("RX " + HexUtil.hex(payload));
            if (expected != null && reply == null && expected.test(payload)) {
                reply = payload;
                notifyAll();
                return;
            }
            if (isSettingNotification(payload)) onSettingChanged.run();
        }

        void close() {
            synchronized (this) {
                if (closed) return;
                closed = true;
                notifyAll();
            }
            closeTransport.run();
        }
    }
}
