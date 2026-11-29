package io.github.thelok1s.orchestra;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

import org.junit.Test;

public class SonyMdrCodecTest {
    @Test public void escapesPayloadAndChecksum() {
        byte[] payload = hex("3c 3d 3e");
        byte[] wire = hex("3e 0c 01 00 00 00 03 3d 2c 3d 2d 3d 2e c7 3c");
        assertArrayEquals(wire, SonyMdrCodec.encode(SonyMdrCodec.DATA_MDR, 1, payload));

        byte[] escapedChecksum = hex("3e 0c 00 00 00 00 01 2f 3d 2c 3c");
        assertArrayEquals(escapedChecksum, SonyMdrCodec.encode(SonyMdrCodec.DATA_MDR, 0, hex("2f")));
        assertArrayEquals(hex("2f"), new SonyMdrCodec.Decoder().feed(escapedChecksum).get(0).payload());
    }

    @Test public void retainsPartialFrameAcrossReadsAndDecodesMultipleFrames() {
        SonyMdrCodec.Decoder decoder = new SonyMdrCodec.Decoder();
        assertTrue(decoder.feed(hex("ff 3e 0c 01 00 00 00 03 3d")).isEmpty());
        assertTrue(decoder.feed(hex("2c 3d 2d 3d"), 1).isEmpty());
        List<SonyMdrCodec.Frame> frames =
                decoder.feed(hex("3d 2d 3d 2e c7 3c 3e 01 00 00 00 00 00 01 3c"));
        assertEquals(2, frames.size());
        assertEquals(SonyMdrCodec.DATA_MDR, frames.get(0).type());
        assertEquals(1, frames.get(0).sequence());
        assertArrayEquals(hex("3c 3d 3e"), frames.get(0).payload());
        assertEquals(SonyMdrCodec.ACK, frames.get(1).type());
        assertEquals(0, frames.get(1).sequence());
        assertArrayEquals(new byte[0], frames.get(1).payload());
    }

    @Test public void rejectsBadChecksumInvalidLengthAndInvalidEscapesThenResynchronizes() {
        SonyMdrCodec.Decoder decoder = new SonyMdrCodec.Decoder();
        assertTrue(decoder.feed(hex("3e 0c 00 00 00 00 01 23 31 3c")).isEmpty());
        assertTrue(decoder.feed(hex("3e 0c 00 00 00 00 02 23 31 3c")).isEmpty());
        assertTrue(decoder.feed(hex("3e 0c 00 00 00 00 01 3d 13 30 3c")).isEmpty());
        assertTrue(decoder.feed(hex("3e 0c 00 3d")).isEmpty());
        assertEquals(1, decoder.feed(hex("3e 01 00 00 00 00 00 01 3c")).size());
    }

    @Test public void encodesAckWithOppositeSequence() {
        assertArrayEquals(hex("3e 01 01 00 00 00 00 02 3c"), SonyMdrCodec.ack(0));
        assertArrayEquals(hex("3e 01 00 00 00 00 00 01 3c"), SonyMdrCodec.ack(1));
    }

    @Test public void discardsOversizedFrameAndRecoversAtNextStart() {
        SonyMdrCodec.Decoder decoder = new SonyMdrCodec.Decoder();
        byte[] oversized = SonyMdrCodec.encode(SonyMdrCodec.DATA_MDR, 0, new byte[65537]);
        assertTrue(decoder.feed(oversized, oversized.length - 1).isEmpty());
        assertTrue(decoder.feed(hex("00 00")).isEmpty());
        assertEquals(1, decoder.feed(SonyMdrCodec.ack(0)).size());
        assertTrue(decoder.feed(oversized).isEmpty());
    }

    @Test public void handlesXm6SingleBattery() {
        assertArrayEquals(hex("22 00"), SonyMdrCodec.batteryQuery());
        assertEquals(58, SonyMdrCodec.decodeBattery(hex("23 00 3a 00")));
        assertEquals(0, SonyMdrCodec.decodeBattery(hex("23 00 00 00")));
        assertEquals(100, SonyMdrCodec.decodeBattery(hex("23 00 64 01")));
        assertEquals(-1, SonyMdrCodec.decodeBattery(hex("23 00 ff 00")));
        assertEquals(-1, SonyMdrCodec.decodeBattery(hex("23 00 3a")));
        assertEquals(-1, SonyMdrCodec.decodeBattery(hex("23 01 3a 00")));
    }

    @Test public void decodesXm6ModeReplyAndNotificationsAndEncodesCapturedWrites() {
        assertArrayEquals(hex("66 19"), SonyMdrCodec.modeQuery());
        SonyMdrCodec.ModeReport off = SonyMdrCodec.decodeMode(hex("67 19 01 00 00 00 14 00 00"));
        assertNotNull(off);
        assertEquals("off", off.mode());
        assertArrayEquals(hex("68 19 01 00 00 00 14 00 00"), off.setModePayload("off"));
        assertArrayEquals(hex("68 19 01 01 00 00 14 00 00"), off.setModePayload("anc"));
        assertArrayEquals(hex("68 19 01 01 01 00 14 00 00"), off.setModePayload("transparency"));
        assertNull(off.setModePayload("unknown"));
        assertEquals("anc", SonyMdrCodec.decodeMode(hex("69 19 01 01 00 00 14 00 00")).mode());
        assertEquals("transparency", SonyMdrCodec.decodeMode(hex("69 19 01 01 01 00 14 00 00")).mode());
        assertNull(SonyMdrCodec.decodeMode(hex("69 19 01 01 01 00 14 00")));
        assertNull(SonyMdrCodec.decodeMode(hex("69 17 01 01 01 00 14 00 00")));
        assertNull(SonyMdrCodec.decodeMode(hex("69 19 01 01 02 00 14 00 00")));
    }

    @Test public void preservesLiveModeParametersAndDoesNotMutateReport() {
        byte[] payload = hex("69 19 01 01 01 01 0d 01 04");
        SonyMdrCodec.ModeReport report = SonyMdrCodec.decodeMode(payload);
        assertNotNull(report);
        Arrays.fill(payload, (byte) 0);
        byte[] command = report.setModePayload("anc");
        assertArrayEquals(hex("68 19 01 01 00 01 0d 01 04"), command);
        Arrays.fill(command, (byte) 0);
        assertArrayEquals(hex("68 19 01 00 00 01 0d 01 04"), report.setModePayload("off"));
        assertEquals("transparency", report.mode());
    }

    private static byte[] hex(String value) {
        return HexFormat.of().parseHex(value.replace(" ", ""));
    }
}
