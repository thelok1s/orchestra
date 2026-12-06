package io.github.thelok1s.orchestra;

import android.bluetooth.BluetoothAdapter;

/**
 * Registry for transport and framing engines used by the settings provider and the app.
 */
public interface ControlEngine {
    boolean applyMode(BluetoothAdapter a, String mac, DeviceDef def, DeviceDef.Func f, String optId);
    String readMode(BluetoothAdapter a, String mac, DeviceDef def, DeviceDef.Func f);
    boolean applyToggle(BluetoothAdapter a, String mac, DeviceDef def, DeviceDef.Func f, boolean on);
    Boolean readToggle(BluetoothAdapter a, String mac, DeviceDef def, DeviceDef.Func f);
    String readInfo(BluetoothAdapter adapter, String mac, DeviceDef def, DeviceDef.Func f);
    boolean applyLevel(BluetoothAdapter a, String mac, DeviceDef def, DeviceDef.Func f, int value);
    Integer readLevel(BluetoothAdapter a, String mac, DeviceDef def, DeviceDef.Func f);
    void registerListener(String mac, String key, Runnable onChange);
    void unregisterListener(String mac, String key);

    /**
     * Optional batched read: funcId → current optId ("on"/"off" for toggles) for many functions in
     * one device exchange. Returns null if this engine doesn't batch, and the caller falls back to
     * per-function reads. Lets a device that reports all state in one status packet be pre-checked
     * cheaply. Default: no batch.
     */
    default java.util.Map<String, String> readStatus(BluetoothAdapter a, String mac, DeviceDef def,
                                                     java.util.List<DeviceDef.Func> funcs) {
        return null;
    }

    ControlEngine RFCOMM = new ControlEngine() {
        public boolean applyMode(BluetoothAdapter a, String mac, DeviceDef def, DeviceDef.Func f, String optId) {
            return RfcommEngine.applyMode(a, mac, def, f, optId);
        }
        public String readMode(BluetoothAdapter a, String mac, DeviceDef def, DeviceDef.Func f) {
            return RfcommEngine.readMode(a, mac, def, f);
        }
        public boolean applyToggle(BluetoothAdapter a, String mac, DeviceDef def, DeviceDef.Func f, boolean on) {
            return RfcommEngine.applyToggle(a, mac, def, f, on);
        }
        public Boolean readToggle(BluetoothAdapter a, String mac, DeviceDef def, DeviceDef.Func f) {
            return RfcommEngine.readToggle(a, mac, def, f);
        }
        @Override public String readInfo(BluetoothAdapter a, String mac, DeviceDef d, DeviceDef.Func f) {
            return null; // RFCOMM has no info/push functions today
        }
        @Override public boolean applyLevel(BluetoothAdapter a, String mac, DeviceDef def, DeviceDef.Func f, int value) {
            return RfcommEngine.applyLevel(a, mac, def, f, value); // single-value level/slider over soundcore_v1
        }
        @Override public Integer readLevel(BluetoothAdapter a, String mac, DeviceDef def, DeviceDef.Func f) {
            return RfcommEngine.readLevel(a, mac, def, f);
        }
        @Override public void registerListener(String mac, String key, Runnable onChange) { /* no push channel */ }
        @Override public void unregisterListener(String mac, String key) { /* no-op */ }
        @Override public java.util.Map<String, String> readStatus(BluetoothAdapter a, String mac,
                DeviceDef def, java.util.List<DeviceDef.Func> funcs) {
            return RfcommEngine.readStatus(a, mac, def, funcs); // one status packet -> many controls
        }
    };

    // AAP is brokered: the SystemUI-resident AapBroker owns the socket. This app-process engine
    // NEVER opens an L2CAP socket — sets go out as AAP_CMD broadcasts, reads come from the
    // broadcast-fed AapState cache (populated by AacpClientBridge from AAP_STATE).
    ControlEngine AACP = new ControlEngine() {
        public boolean applyMode(BluetoothAdapter a, String mac, DeviceDef def, DeviceDef.Func f, String optId) {
            if (f == null) return false;
            String valueHex = f.optionValues.get(optId);
            if (valueHex == null) { android.util.Log.w(DeviceDef.TAG, "AACP no option_value for " + optId); return false; }
            int modeByte;
            try { modeByte = Integer.parseInt(valueHex, 16); }
            catch (NumberFormatException e) { android.util.Log.w(DeviceDef.TAG, "AACP bad option_value hex: " + valueHex); return false; }
            if (f.getFeatureByte() >= 0) {
                AacpClientBridge.sendFeature(mac, f.getFeatureByte(), modeByte);
                AapState.forMac(mac).setValue(f.id, modeByte); // optimistic echo (generic cache)
            } else {
                AacpClientBridge.sendCommand(mac, "anc", modeByte);
            }
            AapState.forMac(mac).setAncMode(modeByte); // Fix 2: optimistic echo (typed); broker reconciles on next push
            return true;
        }
        public String readMode(BluetoothAdapter a, String mac, DeviceDef def, DeviceDef.Func f) {
            if (f == null) return null;
            Integer mode = AapState.forMac(mac).getValue(f.id);
            if (mode == null) mode = AapState.forMac(mac).getAncMode();
            if (mode == null) return null;
            return f.valueMap.get(String.format("%02x", mode & 0xff));
        }
        public boolean applyToggle(BluetoothAdapter a, String mac, DeviceDef def, DeviceDef.Func f, boolean on) {
            if (f == null) return false;
            if (f.getFeatureByte() >= 0) {
                String valueHex = f.optionValues.get(on ? "on" : "off");
                if (valueHex == null) { android.util.Log.w(DeviceDef.TAG, "AACP no option_value for " + (on ? "on" : "off")); return false; }
                int vb;
                try { vb = Integer.parseInt(valueHex, 16); }
                catch (NumberFormatException e) { android.util.Log.w(DeviceDef.TAG, "AACP bad option_value hex: " + valueHex); return false; }
                AacpClientBridge.sendFeature(mac, f.getFeatureByte(), vb);
                AapState.forMac(mac).setValue(f.id, vb); // optimistic echo (generic cache)
                return true;
            }
            // Legacy fallback: only conversational_awareness is wired via the dedicated "ca" op.
            if (!"conversational_awareness".equals(f.id)) {
                android.util.Log.w(DeviceDef.TAG, "AACP applyToggle: unsupported toggle " + f.id);
                return false;
            }
            AacpClientBridge.sendCommand(mac, "ca", on ? 1 : 0);
            AapState.forMac(mac).setCaEnabled(on); // Fix 2: optimistic echo; broker reconciles
            return true;
        }
        public Boolean readToggle(BluetoothAdapter a, String mac, DeviceDef def, DeviceDef.Func f) {
            if (f != null) {
                Integer b = AapState.forMac(mac).getValue(f.id);
                if (b != null) {
                    String id = f.valueMap.get(String.format("%02x", b & 0xff));
                    return id == null ? null : "on".equals(id);
                }
            }
            return AapState.forMac(mac).getCaEnabled();
        }
        @Override public String readInfo(BluetoothAdapter a, String mac, DeviceDef d, DeviceDef.Func f) {
            if (f == null) return null;
            if ("battery".equals(f.id)) return AapState.forMac(mac).batterySummary();
            if ("ear_detection".equals(f.id)) return AapState.forMac(mac).earSummary();
            return null;
        }
        @Override public boolean applyLevel(BluetoothAdapter a, String mac, DeviceDef def, DeviceDef.Func f, int value) {
            if (f == null || f.featureByte < 0) return false;
            int v = Math.max(f.min, Math.min(f.max, value));
            AacpClientBridge.sendFeature(mac, f.featureByte, v);
            AapState.forMac(mac).setValue(f.id, v); // optimistic echo (generic cache)
            // Task 2 spike: 0x2E is NOT echoed on write (buds only report it at bring-up / on
            // physical change), so the optimistic echo here is load-bearing, exactly like ANC/CA.
            if ("adaptive_strength".equals(f.id)) AapState.forMac(mac).setAdaptiveStrength(v);
            return true;
        }
        @Override public Integer readLevel(BluetoothAdapter a, String mac, DeviceDef def, DeviceDef.Func f) {
            if (f == null) return null;
            Integer v = AapState.forMac(mac).getValue(f.id);
            return v != null ? v : AapState.forMac(mac).getAdaptiveStrength();
        }
        @Override public void registerListener(String mac, String key, Runnable onChange) {
            AacpEngine.registerListener(mac, key, onChange);
        }
        @Override public void unregisterListener(String mac, String key) {
            AacpEngine.unregisterListener(mac, key);
        }
    };

    /**
     * Shokz shokz_v1 engine: two-format binary TLV over RFCOMM SPP (confirmed on OpenSwim Pro).
     * Functions declare their framing via setCommand="shokz_A|B:0xCMD_ID:valSz:readCmdId".
     */
    ControlEngine SHOKZ = new ControlEngine() {
        public boolean applyMode(BluetoothAdapter a, String mac, DeviceDef def, DeviceDef.Func f, String optId) {
            return ShokzEngine.applyMode(a, mac, def, f, optId);
        }
        public String readMode(BluetoothAdapter a, String mac, DeviceDef def, DeviceDef.Func f) {
            return ShokzEngine.readMode(a, mac, def, f);
        }
        public boolean applyToggle(BluetoothAdapter a, String mac, DeviceDef def, DeviceDef.Func f, boolean on) {
            return ShokzEngine.applyToggle(a, mac, def, f, on);
        }
        public Boolean readToggle(BluetoothAdapter a, String mac, DeviceDef def, DeviceDef.Func f) {
            return ShokzEngine.readToggle(a, mac, def, f);
        }
        @Override public String readInfo(BluetoothAdapter a, String mac, DeviceDef def, DeviceDef.Func f) {
            return ShokzEngine.readInfo(a, mac, def, f);
        }
        @Override public boolean applyLevel(BluetoothAdapter a, String mac, DeviceDef def, DeviceDef.Func f, int value) {
            return ShokzEngine.applyLevel(a, mac, def, f, value); // mp3_volume slider (frame_template patch)
        }
        @Override public Integer readLevel(BluetoothAdapter a, String mac, DeviceDef def, DeviceDef.Func f) {
            return ShokzEngine.readLevel(a, mac, def, f);
        }
        @Override public void registerListener(String mac, String key, Runnable onChange) { /* no push channel */ }
        @Override public void unregisterListener(String mac, String key) { /* no-op */ }
    };

    /** Samsung Galaxy Buds "samsung_v1" SPP framing (see {@link SamsungEngine}). */
    ControlEngine SAMSUNG = new ControlEngine() {
        public boolean applyMode(BluetoothAdapter a, String mac, DeviceDef def, DeviceDef.Func f, String optId) {
            return SamsungEngine.applyMode(a, mac, def, f, optId);
        }
        public String readMode(BluetoothAdapter a, String mac, DeviceDef def, DeviceDef.Func f) {
            return SamsungEngine.readMode(a, mac, def, f);
        }
        public boolean applyToggle(BluetoothAdapter a, String mac, DeviceDef def, DeviceDef.Func f, boolean on) {
            return SamsungEngine.applyToggle(a, mac, def, f, on);
        }
        public Boolean readToggle(BluetoothAdapter a, String mac, DeviceDef def, DeviceDef.Func f) {
            return SamsungEngine.readToggle(a, mac, def, f);
        }
        @Override public String readInfo(BluetoothAdapter a, String mac, DeviceDef def, DeviceDef.Func f) {
            return null;
        }
        @Override public boolean applyLevel(BluetoothAdapter a, String mac, DeviceDef def, DeviceDef.Func f, int value) {
            return SamsungEngine.applyLevel(a, mac, def, f, value);
        }
        @Override public Integer readLevel(BluetoothAdapter a, String mac, DeviceDef def, DeviceDef.Func f) {
            return SamsungEngine.readLevel(a, mac, def, f);
        }
        @Override public void registerListener(String mac, String key, Runnable onChange) { /* no push channel */ }
        @Override public void unregisterListener(String mac, String key) { /* no-op */ }
    };

    /** Bose BMAP "bose_v1" SPP framing (see {@link BoseEngine}). */
    ControlEngine BOSE = new ControlEngine() {
        public boolean applyMode(BluetoothAdapter a, String mac, DeviceDef def, DeviceDef.Func f, String optId) {
            return BoseEngine.applyMode(a, mac, def, f, optId);
        }
        public String readMode(BluetoothAdapter a, String mac, DeviceDef def, DeviceDef.Func f) {
            return BoseEngine.readMode(a, mac, def, f);
        }
        public boolean applyToggle(BluetoothAdapter a, String mac, DeviceDef def, DeviceDef.Func f, boolean on) {
            return BoseEngine.applyToggle(a, mac, def, f, on);
        }
        public Boolean readToggle(BluetoothAdapter a, String mac, DeviceDef def, DeviceDef.Func f) {
            return BoseEngine.readToggle(a, mac, def, f);
        }
        @Override public String readInfo(BluetoothAdapter a, String mac, DeviceDef def, DeviceDef.Func f) {
            return null;
        }
        @Override public boolean applyLevel(BluetoothAdapter a, String mac, DeviceDef def, DeviceDef.Func f, int value) {
            return BoseEngine.applyLevel(a, mac, def, f, value);
        }
        @Override public Integer readLevel(BluetoothAdapter a, String mac, DeviceDef def, DeviceDef.Func f) {
            return BoseEngine.readLevel(a, mac, def, f);
        }
        @Override public void registerListener(String mac, String key, Runnable onChange) { /* no push channel */ }
        @Override public void unregisterListener(String mac, String key) { /* no-op */ }
    };

    /** BBK (OnePlus / OPPO / realme) "opo_v1" SPP framing (see {@link OpoEngine}). */
    ControlEngine OPO = new ControlEngine() {
        public boolean applyMode(BluetoothAdapter a, String mac, DeviceDef def, DeviceDef.Func f, String optId) {
            return OpoEngine.applyMode(a, mac, def, f, optId);
        }
        public String readMode(BluetoothAdapter a, String mac, DeviceDef def, DeviceDef.Func f) {
            return OpoEngine.readMode(a, mac, def, f);
        }
        public boolean applyToggle(BluetoothAdapter a, String mac, DeviceDef def, DeviceDef.Func f, boolean on) {
            return OpoEngine.applyToggle(a, mac, def, f, on);
        }
        public Boolean readToggle(BluetoothAdapter a, String mac, DeviceDef def, DeviceDef.Func f) {
            return OpoEngine.readToggle(a, mac, def, f);
        }
        @Override public String readInfo(BluetoothAdapter a, String mac, DeviceDef def, DeviceDef.Func f) {
            return null;
        }
        @Override public boolean applyLevel(BluetoothAdapter a, String mac, DeviceDef def, DeviceDef.Func f, int value) {
            return OpoEngine.applyLevel(a, mac, def, f, value);
        }
        @Override public Integer readLevel(BluetoothAdapter a, String mac, DeviceDef def, DeviceDef.Func f) {
            return OpoEngine.readLevel(a, mac, def, f);
        }
        @Override public void registerListener(String mac, String key, Runnable onChange) { /* no push channel */ }
        @Override public void unregisterListener(String mac, String key) { /* no-op */ }
    };

    ControlEngine SONY = new SonyEngine();

    /** @return the engine for a transport/framing key, or null if this app build can't drive it. */
    static ControlEngine forTransport(String transport) {
        if ("rfcomm".equals(transport)) return RFCOMM;
        if ("aacp".equals(transport)) return AACP;
        if ("shokz_v1".equals(transport)) return SHOKZ;
        if ("samsung_v1".equals(transport)) return SAMSUNG;
        if ("bose_v1".equals(transport)) return BOSE;
        if ("opo_v1".equals(transport)) return OPO;
        if (SonyEngine.FRAMING.equals(transport)) return SONY;
        return null;
    }

    /**
     * Resolve the engine for a function. A channel's {@code protocol.framing} names a codec that
     * overrides the raw transport (e.g. Shokz runs a "shokz_v1" codec over an rfcomm SPP socket, so
     * it must route to {@link #SHOKZ}, not the Soundcore {@link #RFCOMM} engine). Falls back to the
     * transport when no framing-specific engine exists. The single entry point the provider +
     * in-app screen use, so control routing stays device-agnostic instead of hard-coding one engine.
     */
    static ControlEngine forFunc(DeviceDef.Func f) {
        if (f == null) return null;
        if (f.framing != null) {
            ControlEngine byFraming = forTransport(f.framing);
            if (byFraming != null) return byFraming;
        }
        return forTransport(f.transport);
    }
}
