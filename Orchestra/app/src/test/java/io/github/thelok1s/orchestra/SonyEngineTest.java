package io.github.thelok1s.orchestra;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.HexFormat;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

public class SonyEngineTest {
    @Test public void modeWritePreservesSettingsAndWaitsForMatchingNotification() throws Exception {
        AtomicInteger writes = new AtomicInteger();
        AtomicInteger changes = new AtomicInteger();
        try (Headset headset = new Headset((request, replies) -> {
            if (writes.getAndIncrement() == 0) {
                assertEquals(0, request.sequence());
                assertArrayEquals(bytes("6619"), request.payload());
                // The reply can be processed before the transport ACK arrives.
                replies.data(0, "671901010001130101");
            } else {
                assertEquals(1, request.sequence());
                assertArrayEquals(bytes("681901010101130101"), request.payload());
                replies.ack(0); // Late ACK for the previous query must not confirm the write.
                replies.data(1, "691901010001130101");
                replies.ack(1);
                replies.data(0, "691901010101130101");
            }
        }, changes::incrementAndGet)) {
            assertTrue(SonyEngine.setMode(headset.connection, SonyMdrCodec.TRANSPARENCY, 1000));
            assertEquals(2, writes.get());
            assertEquals(1, changes.get());
            assertEquals(3, headset.dataAcks.get());
        }
    }

    @Test public void transportAckAndModeReplyDoNotConfirmAWrite() throws Exception {
        AtomicInteger writes = new AtomicInteger();
        try (Headset headset = new Headset((request, replies) -> {
            replies.ack(request.sequence());
            replies.data(writes.getAndIncrement() & 1, "671901010000140000");
        }, () -> {})) {
            IOException failure = assertThrows(IOException.class,
                    () -> SonyEngine.setMode(headset.connection, SonyMdrCodec.OFF, 100));
            assertTrue(failure.getMessage().contains("0x68"));
            assertEquals(2, writes.get());
        }
    }

    @Test public void physicalButtonNotificationIsAckedAndDeliveredWhileIdle() throws Exception {
        CountDownLatch changed = new CountDownLatch(1);
        try (Headset headset = new Headset((request, replies) -> {
            throw new AssertionError("Unexpected application request");
        }, changed::countDown)) {
            headset.data(0, "691901010100140000");
            assertTrue(changed.await(1, TimeUnit.SECONDS));
            assertEquals(1, headset.dataAcks.get());
        }
    }

    @Test public void autoAmbientWriteEchoesModeReportAndConfirmsByReadBack() throws Exception {
        DeviceDef.Func func = func("{\"id\":\"auto_ambient\",\"type\":\"toggle\","
                + "\"set\":{\"command\":\"6819\",\"state_values\":{\"on\":\"01\",\"off\":\"00\"}},"
                + "\"read\":{\"command\":\"6619\",\"response_command\":\"6719\",\"state_byte_index\":7,"
                + "\"value_map\":{\"01\":\"on\",\"00\":\"off\"}}}");
        String[] state = {"671901010100 0a0002".replace(" ", "")};
        AtomicInteger writes = new AtomicInteger();
        try (Headset headset = new Headset((request, replies) -> {
            replies.ack(request.sequence());
            byte[] payload = request.payload();
            if ((payload[0] & 0xff) == 0x66) {
                replies.data(0, state[0]);
            } else {
                writes.incrementAndGet();
                assertArrayEquals(bytes("681901010100 0a0102".replace(" ", "")), payload);
                state[0] = "671901010100 0a0102".replace(" ", "");
                replies.data(0, "691901010100 0a0102".replace(" ", ""));
            }
        }, () -> {})) {
            assertTrue(SonyEngine.writeParam(headset.connection, func, 0x01, 1000));
            assertEquals(1, writes.get());
            // Already on: no second SET goes out.
            assertTrue(SonyEngine.writeParam(headset.connection, func, 0x01, 1000));
            assertEquals(1, writes.get());
        }
    }

    @Test public void ignoredPresetIsReportedAsFailedAfterAckOnly() throws Exception {
        DeviceDef.Func func = func("{\"id\":\"eq_preset\",\"type\":\"list\","
                + "\"options\":[{\"id\":\"off\"},{\"id\":\"clear\"}],"
                + "\"set\":{\"command\":\"5800\",\"payload_template\":\"{value}00\","
                + "\"option_values\":{\"off\":\"00\",\"clear\":\"31\"}},"
                + "\"read\":{\"command\":\"5600\",\"response_command\":\"5700\",\"state_byte_index\":2}}");
        AtomicInteger sets = new AtomicInteger();
        try (Headset headset = new Headset((request, replies) -> {
            replies.ack(request.sequence());
            if ((request.payload()[0] & 0xff) == 0x56) {
                replies.data(0, "570000 0a 06060606060606060606".replace(" ", ""));
            } else {
                sets.incrementAndGet();
                assertArrayEquals(bytes("58001000"), request.payload());
            }
        }, () -> {})) {
            assertTrue(!SonyEngine.writeParam(headset.connection, func, 0x10, 100));
            assertEquals(1, sets.get());
            // The link is still usable: the ACK kept the sequence in step.
            assertEquals(0, SonyEngine.readParamValue(headset.connection, func));
        }
    }

    @Test public void classifiesSettingNotifications() {
        assertTrue(SonyEngine.isSettingNotification(bytes("693002")));
        assertTrue(SonyEngine.isSettingNotification(bytes("d9d30001")));
        assertTrue(SonyEngine.isSettingNotification(bytes("691901010100140000")));
        assertTrue(!SonyEngine.isSettingNotification(bytes("69190101")));
        assertTrue(!SonyEngine.isSettingNotification(bytes("99000701")));
        assertTrue(!SonyEngine.isSettingNotification(bytes("671901010100140000")));
    }

    private static DeviceDef.Func func(String json) throws Exception {
        return DeviceDef.parseFuncForTest(new org.json.JSONObject(json));
    }

    private static byte[] bytes(String hex) { return HexFormat.of().parseHex(hex); }

    private interface Script {
        void request(SonyMdrCodec.Frame request, Headset replies) throws IOException;
    }

    private static final class Headset implements AutoCloseable {
        final PipedInputStream input = new PipedInputStream();
        final PipedOutputStream toApp = new PipedOutputStream(input);
        final SonyEngine.Connection connection;
        final AtomicInteger dataAcks = new AtomicInteger();

        Headset(Script script, Runnable onModeChanged) throws IOException {
            SonyMdrCodec.Decoder decoder = new SonyMdrCodec.Decoder();
            OutputStream fromApp = new OutputStream() {
                @Override public void write(int value) {
                    throw new AssertionError("Expected a complete MDR frame");
                }

                @Override public void write(byte[] frame) throws IOException {
                    for (SonyMdrCodec.Frame decoded : decoder.feed(frame)) {
                        if (decoded.type() == SonyMdrCodec.ACK) {
                            dataAcks.incrementAndGet();
                        } else {
                            script.request(decoded, Headset.this);
                        }
                    }
                }
            };
            connection = new SonyEngine.Connection(input, fromApp, () -> {
                try { toApp.close(); }
                catch (IOException e) { throw new AssertionError(e); }
            }, onModeChanged, "", false);
        }

        void data(int sequence, String payload) throws IOException {
            toApp.write(SonyMdrCodec.encode(SonyMdrCodec.DATA_MDR, sequence, bytes(payload)));
            toApp.flush();
        }

        void ack(int sequence) throws IOException {
            toApp.write(SonyMdrCodec.ack(sequence));
            toApp.flush();
        }

        @Override public void close() throws IOException {
            connection.close();
            input.close();
        }
    }
}
