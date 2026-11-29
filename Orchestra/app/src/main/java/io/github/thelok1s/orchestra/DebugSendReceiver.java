package io.github.thelok1s.orchestra;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * Debug helper to probe arbitrary RFCOMM control sequences against an enabled device, e.g. to
 * verify composite sound-mode sub-fields (ANC level, wind, transparency level) that have no native
 * UI yet. Fire with:
 *   adb shell am broadcast -a io.github.thelok1s.orchestra.DEBUG_SEND \
 *       --es mac F4:9D:8A:63:E5:F7 --es cmd 0681 --es payload 003000000005
 * Logs the TX frame + any reply to logcat tag "Orchestra". The device must be enabled in Devices.
 */
public class DebugSendReceiver extends BroadcastReceiver {
    static final String ACTION = "io.github.thelok1s.orchestra.DEBUG_SEND";
    static final String ACTION_AACP = "io.github.thelok1s.orchestra.AACP_TEST";
    static final String ACTION_AACP_MF = "io.github.thelok1s.orchestra.AACP_MF";
    static final String ACTION_OPO = "io.github.thelok1s.orchestra.OPO_SEND";
    /**
     * Reads (and optionally sets) manifest functions through the production Sony engine:
     *   adb shell am broadcast -a io.github.thelok1s.orchestra.SONY_PROBE -p io.github.thelok1s.orchestra \
     *       --es mac AA:BB:CC:DD:EE:FF [--es fn auto_ambient] [--es value on]
     * Without fn every function is read; value is an option id, on/off, or a level number.
     */
    static final String ACTION_SONY = "io.github.thelok1s.orchestra.SONY_PROBE";
    /** BBK (OnePlus / OPPO / realme) OPO control service; default for {@link #ACTION_OPO}. */
    private static final String OPO_UUID = "0000079a-d102-11e1-9b23-00025b00a5a5";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        final String action = intent.getAction();
        if (ACTION_AACP.equals(action)) { handleAacpTest(context, intent); return; }
        if (ACTION_AACP_MF.equals(action)) { handleAacpManifest(context, intent); return; }
        if (ACTION_OPO.equals(action)) { handleOpo(context, intent); return; }
        if (ACTION_SONY.equals(action)) { handleSony(context, intent); return; }
        if (!ACTION.equals(action)) return;
        final String mac = intent.getStringExtra("mac");
        final String cmd = intent.getStringExtra("cmd");
        final String payload = intent.getStringExtra("payload"); // may be null
        if (mac == null || cmd == null) {
            Log.w(DeviceDef.TAG, "DEBUG_SEND: need --es mac and --es cmd");
            return;
        }
        final String address = mac.toUpperCase();
        final Context app = context.getApplicationContext();
        final PendingResult pr = goAsync();
        new Thread(() -> {
            try {
                DeviceDef def = DeviceDef.forAddress(address);
                if (def == null) {
                    Log.w(DeviceDef.TAG, "DEBUG_SEND: no enabled def for " + address);
                    return;
                }
                BluetoothManager bm = (BluetoothManager) app.getSystemService(Context.BLUETOOTH_SERVICE);
                BluetoothAdapter adapter = bm != null ? bm.getAdapter() : null;
                if (adapter == null) return;
                Log.i(DeviceDef.TAG, "DEBUG_SEND " + address + " cmd=" + cmd + " payload=" + payload);
                String reply = RfcommEngine.sendRaw(adapter, address, def, cmd, payload);
                Log.i(DeviceDef.TAG, "DEBUG_SEND reply=" + reply);
            } finally {
                pr.finish();
            }
        }).start();
    }

    private void handleSony(Context context, Intent intent) {
        final String mac = intent.getStringExtra("mac");
        if (mac == null) { Log.w(DeviceDef.TAG, "SONY_PROBE: need --es mac"); return; }
        final String address = mac.toUpperCase();
        final String only = intent.getStringExtra("fn");
        final String value = intent.getStringExtra("value");
        final Context app = context.getApplicationContext();
        final PendingResult pr = goAsync();
        new Thread(() -> {
            try {
                DeviceDef def = DeviceDef.forAddress(address);
                BluetoothManager bm = (BluetoothManager) app.getSystemService(Context.BLUETOOTH_SERVICE);
                BluetoothAdapter adapter = bm != null ? bm.getAdapter() : null;
                if (def == null || adapter == null) {
                    Log.w(DeviceDef.TAG, "SONY_PROBE: no enabled def or adapter for " + address);
                    return;
                }
                for (DeviceDef.Func f : def.functions) {
                    if (only != null && !only.equals(f.id)) continue;
                    ControlEngine engine = ControlEngine.forFunc(f);
                    if (engine == null) continue;
                    String result;
                    if (value != null) {
                        boolean ok;
                        if (f.isToggle()) ok = engine.applyToggle(adapter, address, def, f, "on".equals(value));
                        else if (f.isLevel() || f.isSlider()) ok = engine.applyLevel(adapter, address, def, f, Integer.parseInt(value));
                        else ok = engine.applyMode(adapter, address, def, f, value);
                        result = "set " + value + " ok=" + ok + " now=" + read(engine, adapter, address, def, f);
                    } else {
                        result = read(engine, adapter, address, def, f);
                    }
                    Log.i(DeviceDef.TAG, "SONY_PROBE " + f.id + " (" + f.type + ") " + result);
                }
                Log.i(DeviceDef.TAG, "SONY_PROBE done");
            } catch (RuntimeException e) {
                Log.w(DeviceDef.TAG, "SONY_PROBE failed", e);
            } finally {
                pr.finish();
            }
        }).start();
    }

    private static String read(ControlEngine engine, BluetoothAdapter adapter, String address,
                               DeviceDef def, DeviceDef.Func f) {
        if (f.isInfoRow()) return String.valueOf(engine.readInfo(adapter, address, def, f));
        if (f.isToggle()) return String.valueOf(engine.readToggle(adapter, address, def, f));
        if (f.isLevel() || f.isSlider()) return String.valueOf(engine.readLevel(adapter, address, def, f));
        return String.valueOf(engine.readMode(adapter, address, def, f));
    }

    private void handleAacpManifest(Context context, Intent intent) {
        final String mac = intent.getStringExtra("mac");
        if (mac == null) { Log.w(DeviceDef.TAG, "AACP_MF: need --es mac"); return; }
        final String address = mac.toUpperCase();
        final String optId = intent.getStringExtra("mode"); // off|anc|transparency|adaptive, or absent = read
        final Context app = context.getApplicationContext();
        final PendingResult pr = goAsync();
        new Thread(() -> {
            try {
                BluetoothManager bm = (BluetoothManager) app.getSystemService(Context.BLUETOOTH_SERVICE);
                BluetoothAdapter adapter = bm != null ? bm.getAdapter() : null;
                if (adapter == null) return;
                // Ensure the device is enabled so DeviceDef.forAddress() resolves it.
                if (DeviceStore.enabledId(address) == null) {
                    android.bluetooth.BluetoothDevice dev = adapter.getRemoteDevice(address);
                    java.util.List<String> uuids = new java.util.ArrayList<>();
                    android.os.ParcelUuid[] pu = null;
                    try {
                        pu = dev.getUuids();
                    } catch (SecurityException e) {
                        Log.e(DeviceDef.TAG, "Missing Bluetooth permission for getUuids()", e);
                    }
                    if (pu != null) for (android.os.ParcelUuid p : pu) uuids.add(p.getUuid().toString());
                    String name = null;
                    try {
                        name = dev.getName();
                    } catch (SecurityException e) {
                        Log.e(DeviceDef.TAG, "Missing Bluetooth permission for getName()", e);
                    }
                    String id = DeviceStore.idForBonded(name, uuids, null);
                    if (id == null) { Log.w(DeviceDef.TAG, "AACP_MF: no manifest matches " + address); return; }
                    DeviceStore.setEnabled(address, id, true);
                    Log.i(DeviceDef.TAG, "AACP_MF: enabled " + address + " -> " + id);
                }
                DeviceDef def = DeviceDef.forAddress(address);
                if (def == null || def.soundMode == null) {
                    Log.w(DeviceDef.TAG, "AACP_MF: forAddress null / no soundMode for " + address);
                    return;
                }
                DeviceDef.Func anc = def.soundMode;
                ControlEngine engine = ControlEngine.forTransport(anc.transport);
                if (engine == null) { Log.w(DeviceDef.TAG, "AACP_MF: no engine for transport " + anc.transport); return; }
                Log.i(DeviceDef.TAG, "AACP_MF: def=" + def.id + " func=" + anc.id
                        + " transport=" + anc.transport + " injectable=" + anc.injectable);
                if (optId == null) {
                    String cur = engine.readMode(adapter, address, def, anc);
                    Log.i(DeviceDef.TAG, "AACP_MF read = " + cur);
                } else {
                    boolean ok = engine.applyMode(adapter, address, def, anc, optId);
                    Log.i(DeviceDef.TAG, "AACP_MF set " + optId + " ok=" + ok);
                }
            } finally {
                pr.finish();
            }
        }).start();
    }

    private void handleAacpTest(Context context, Intent intent) {
        final String mac = intent.getStringExtra("mac");
        if (mac == null) { Log.w(DeviceDef.TAG, "AACP_TEST: need --es mac"); return; }
        final String address = mac.toUpperCase();
        final String mode = intent.getStringExtra("mode"); // off|anc|transparency|adaptive, or absent = read
        final Context app = context.getApplicationContext();
        final PendingResult pr = goAsync();
        new Thread(() -> {
            try {
                // The SystemUI broker owns the AAP socket (Plan 6). Reads come from the
                // broadcast-fed cache; sets go out as AAP_CMD via the client bridge — no app-process
                // socket. (A cold cache reads null until the broker publishes state.)
                if (mode == null) {
                    Integer b = AapState.forMac(address).getAncMode();
                    Log.i(DeviceDef.TAG, "AACP_TEST read cached mode byte = " + b);
                } else {
                    int b;
                    switch (mode) {
                        case "off": b = 1; break;
                        case "anc": b = 2; break;
                        case "transparency": b = 3; break;
                        case "adaptive": b = 4; break;
                        default: Log.w(DeviceDef.TAG, "AACP_TEST: bad mode " + mode); return;
                    }
                    AacpClientBridge.sendCommand(address, "anc", b);
                    Log.i(DeviceDef.TAG, "AACP_TEST set " + mode + " (byte " + b + ") dispatched to broker");
                }
            } finally {
                pr.finish();
            }
        }).start();
    }

    /**
     * Probe a raw OPOv1 (BBK) command against a bonded device, with no manifest required — the point
     * is to discover commands before a manifest exists. Fire with:
     * <pre>
     *   adb shell am broadcast -a io.github.thelok1s.orchestra.OPO_SEND \
     *       --es mac 28:04:C6:DB:B6:9A --es cmd 0104 [--es payload 010102] [--es uuid <uuid>]
     * </pre>
     * {@code cmd} is the logical u16 command id (e.g. {@code 0104} = GET feature 0x04); the codec
     * writes it little-endian. Logs the TX frame and any reply to logcat tag "Orchestra".
     */
    private void handleOpo(Context context, Intent intent) {
        final String mac = intent.getStringExtra("mac");
        final String cmd = intent.getStringExtra("cmd");
        if (mac == null || cmd == null) {
            Log.w(DeviceDef.TAG, "OPO_SEND: need --es mac and --es cmd");
            return;
        }
        final String payload = intent.getStringExtra("payload"); // may be null
        final String uuid = intent.getStringExtra("uuid") != null
                ? intent.getStringExtra("uuid") : OPO_UUID;
        final String address = mac.toUpperCase();
        final Context app = context.getApplicationContext();
        final PendingResult pr = goAsync();
        new Thread(() -> {
            try {
                BluetoothManager bm = (BluetoothManager) app.getSystemService(Context.BLUETOOTH_SERVICE);
                BluetoothAdapter adapter = bm != null ? bm.getAdapter() : null;
                if (adapter == null) { Log.w(DeviceDef.TAG, "OPO_SEND: no adapter"); return; }
                final int cmdId = Integer.parseInt(cmd.replaceAll("[^0-9a-fA-F]", ""), 16) & 0xFFFF;
                final int tid = OpoEngine.nextTransferId(address);
                final byte[] frame = OpoEngine.buildFrame(cmd, payload, tid);
                Log.i(DeviceDef.TAG, "OPO_SEND " + address + " cmd=" + cmd + " tid=" + tid
                        + " frame=" + HexUtil.hex(frame));
                SppTransport.withSession(adapter, address, uuid, false, null, (in, out) -> {
                    SppTransport.Rx rx = SppTransport.sendAndAwait(in, out, frame, 2000,
                            (acc, len) -> OpoEngine.findFrame(acc, len, cmdId, tid));
                    if (rx == null) {
                        Log.w(DeviceDef.TAG, "OPO_SEND: no matching reply for " + cmd);
                    } else {
                        Log.i(DeviceDef.TAG, "OPO_SEND reply payload="
                                + HexUtil.hex(OpoEngine.payloadOf(rx.buf, rx.start)));
                    }
                    return null;
                });
            } catch (Exception e) {
                Log.w(DeviceDef.TAG, "OPO_SEND failed: " + e);
            } finally {
                pr.finish();
            }
        }).start();
    }
}
