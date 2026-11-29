package io.github.thelok1s.orchestra;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Sony MDR v2 framing over Classic Bluetooth and WH-1000XM6 control payloads. */
final class SonyMdrCodec {
    static final int ACK = 0x01;
    static final int DATA_MDR = 0x0c;
    static final int DATA_MDR_NO2 = 0x0e;
    static final int MODE_REPLY = 0x67;
    static final int MODE_NOTIFICATION = 0x69;

    static final String OFF = "off";
    static final String ANC = "anc";
    static final String TRANSPARENCY = "transparency";

    private static final int START = 0x3e;
    private static final int END = 0x3c;
    private static final int ESCAPE = 0x3d;
    private static final int ESCAPE_OFFSET = 0x10;
    private static final int HEADER_LENGTH = 6;
    private static final int CHECKSUM_LENGTH = 1;
    // Local buffer limit for a control channel whose replies are typically a few bytes.
    private static final int MAX_BODY_LENGTH = HEADER_LENGTH + 64 * 1024 + CHECKSUM_LENGTH;
    private static final int MODE_TYPE = 0x19;

    private SonyMdrCodec() {}

    record Frame(int type, int sequence, byte[] payload) {}

    static byte[] encode(int type, int sequence, byte[] payload) {
        byte[] header = {
                (byte) type, (byte) (sequence & 1),
                (byte) (payload.length >>> 24), (byte) (payload.length >>> 16),
                (byte) (payload.length >>> 8), (byte) payload.length
        };
        ByteArrayOutputStream wire = new ByteArrayOutputStream();
        wire.write(START);
        int checksum = writeEscaped(wire, header) + writeEscaped(wire, payload);
        writeEscapedByte(wire, checksum & 0xff);
        wire.write(END);
        return wire.toByteArray();
    }

    static byte[] ack(int receivedSequence) {
        return encode(ACK, receivedSequence ^ 1, new byte[0]);
    }

    private static int writeEscaped(ByteArrayOutputStream wire, byte[] bytes) {
        int checksum = 0;
        for (byte b : bytes) {
            int value = b & 0xff;
            writeEscapedByte(wire, value);
            checksum = (checksum + value) & 0xff;
        }
        return checksum;
    }

    private static void writeEscapedByte(ByteArrayOutputStream wire, int value) {
        if (value >= END && value <= START) {
            wire.write(ESCAPE);
            wire.write(value - ESCAPE_OFFSET);
        } else {
            wire.write(value);
        }
    }

    /** Retains an incomplete frame across reads, including a trailing escape byte. */
    static final class Decoder {
        private final ByteArrayOutputStream body = new ByteArrayOutputStream();
        private boolean receiving;
        private boolean escaped;

        List<Frame> feed(byte[] bytes) {
            return feed(bytes, bytes.length);
        }

        List<Frame> feed(byte[] bytes, int length) {
            List<Frame> frames = new ArrayList<>();
            for (int i = 0; i < length; i++) {
                int value = bytes[i] & 0xff;
                if (value == START) {
                    reset(true);
                } else if (receiving) {
                    if (escaped) {
                        int decoded = value + ESCAPE_OFFSET;
                        if (decoded >= END && decoded <= START) {
                            escaped = false;
                            append(decoded);
                        } else {
                            reset(false);
                        }
                    } else if (value == END) {
                        Frame frame = decodeBody(body.toByteArray());
                        if (frame != null) frames.add(frame);
                        reset(false);
                    } else if (value == ESCAPE) {
                        escaped = true;
                    } else {
                        append(value);
                    }
                }
            }
            return frames;
        }

        private void append(int value) {
            if (body.size() == MAX_BODY_LENGTH) {
                reset(false);
            } else {
                body.write(value);
            }
        }

        private void reset(boolean receiving) {
            this.receiving = receiving;
            escaped = false;
            body.reset();
        }

        private static Frame decodeBody(byte[] bytes) {
            if (bytes.length < HEADER_LENGTH + CHECKSUM_LENGTH) return null;
            int length = ((bytes[2] & 0xff) << 24) | ((bytes[3] & 0xff) << 16)
                    | ((bytes[4] & 0xff) << 8) | (bytes[5] & 0xff);
            int payloadEnd = bytes.length - CHECKSUM_LENGTH;
            if (length != payloadEnd - HEADER_LENGTH || (bytes[1] & 0xff) > 1) return null;

            int checksum = 0;
            for (int i = 0; i < payloadEnd; i++) checksum = (checksum + bytes[i]) & 0xff;
            if (checksum != (bytes[payloadEnd] & 0xff)) return null;
            return new Frame(bytes[0] & 0xff, bytes[1], Arrays.copyOfRange(bytes, HEADER_LENGTH, payloadEnd));
        }
    }

    // ---- Generic parameter commands: GET <cmd type> -> RET <cmd+1 type ...>; SET <cmd+2 type ...> ----

    /** True when {@code payload} starts with every byte of {@code prefix}. */
    static boolean startsWith(byte[] payload, byte[] prefix) {
        if (payload == null || prefix == null || prefix.length == 0 || payload.length < prefix.length) {
            return false;
        }
        for (int i = 0; i < prefix.length; i++) if (payload[i] != prefix[i]) return false;
        return true;
    }

    /** The value byte position in a reply. A negative manifest index means the last byte. */
    static int valueIndex(int stateByteIndex, byte[] reply) {
        return stateByteIndex >= 0 ? stateByteIndex : reply.length - 1;
    }

    /** The unsigned value at {@code stateByteIndex}, or -1 when the reply is too short. */
    static int valueAt(byte[] reply, int stateByteIndex) {
        if (reply == null || reply.length == 0) return -1;
        int index = valueIndex(stateByteIndex, reply);
        return index >= 2 && index < reply.length ? reply[index] & 0xff : -1;
    }

    /**
     * Builds a SET payload. With a template, the payload is {@code setCommand} followed by the
     * template, where {@code {value}} is the new value as one hex byte. Without a template, the
     * current reply is echoed with its command bytes replaced and only the value byte changed, so
     * every other field the headset reported goes back untouched.
     */
    static byte[] paramSet(byte[] setCommand, String template, byte[] current, int stateByteIndex,
                           int value) {
        if (setCommand == null || setCommand.length < 2 || value < 0 || value > 0xff) return null;
        String valueHex = String.format("%02x", value);
        if (template != null && !template.isEmpty()) {
            String body = template.replace("{value}", valueHex);
            if (body.contains("{")) return null;
            byte[] tail = HexUtil.unhex(body);
            byte[] command = Arrays.copyOf(setCommand, setCommand.length + tail.length);
            System.arraycopy(tail, 0, command, setCommand.length, tail.length);
            return command;
        }
        if (current == null) return null;
        int index = valueIndex(stateByteIndex, current);
        if (index < setCommand.length || index >= current.length) return null;
        byte[] command = current.clone();
        System.arraycopy(setCommand, 0, command, 0, setCommand.length);
        command[index] = (byte) value;
        return command;
    }

    /** The notification a headset sends after applying a SET: command byte + 1, same type. */
    static byte[] notificationFor(byte[] setCommand) {
        return new byte[] {(byte) ((setCommand[0] & 0xff) + 1), setCommand[1]};
    }

    static byte[] modeQuery() {
        return new byte[] {0x66, MODE_TYPE};
    }

    static byte[] batteryQuery() {
        return new byte[] {0x22, 0x00};
    }

    static int decodeBattery(byte[] payload) {
        if (payload.length != 4 || payload[0] != 0x23 || payload[1] != 0x00) return -1;
        int percent = payload[2] & 0xff;
        return percent <= 100 ? percent : -1;
    }

    static ModeReport decodeMode(byte[] payload) {
        if (payload.length != 9 || payload[1] != MODE_TYPE) return null;
        if (payload[0] != MODE_REPLY && payload[0] != MODE_NOTIFICATION) return null;
        String mode;
        if (payload[3] == 0) {
            mode = OFF;
        } else if (payload[3] == 1 && payload[4] == 0) {
            mode = ANC;
        } else if (payload[3] == 1 && payload[4] == 1) {
            mode = TRANSPARENCY;
        } else {
            return null;
        }
        return new ModeReport(mode, payload);
    }

    static final class ModeReport {
        private final String mode;
        private final byte[] payload;

        private ModeReport(String mode, byte[] payload) {
            this.mode = mode;
            this.payload = payload.clone();
        }

        String mode() {
            return mode;
        }

        byte[] setModePayload(String target) {
            if (!OFF.equals(target) && !ANC.equals(target) && !TRANSPARENCY.equals(target)) {
                return null;
            }
            // Keep the voice focus, ambient level, and Auto Ambient Sound settings from the headset.
            byte[] command = payload.clone();
            command[0] = 0x68;
            command[3] = (byte) (OFF.equals(target) ? 0 : 1);
            command[4] = (byte) (TRANSPARENCY.equals(target) ? 1 : 0);
            return command;
        }
    }
}
