package app.broadcastremote;

import android.os.ParcelUuid;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Device profile: how to send (advertising), how the packet is computed (payload) and which buttons exist.
 * Read and written as JSON, see docs/PROFILE_FORMAT.md.
 */
final class Profile {
    /**
     * One step of a macro: send this code of the profile for holdMs, then the next step.
     * A pause (code PAUSE) sends nothing for holdMs (advertising is stopped, the device just gets no packet).
     * An off step (code OFF) sends the profile's off code for holdMs (like the OFF button).
     */
    static final class Step {
        static final int PAUSE = -1;
        static final int OFF = -2;
        static final int DEFAULT_HOLD_MS = 1000;
        static final int MIN_HOLD_MS = 200;
        static final int MAX_HOLD_MS = 30000;
        static final int MIN_PAUSE_MS = 100;
        static final int MAX_PAUSE_MS = 60000;
        int code;
        int holdMs;

        Step(int code, int holdMs) {
            this.code = code;
            this.holdMs = holdMs;
        }

        boolean isPause() {
            return code == PAUSE;
        }

        boolean isOff() {
            return code == OFF;
        }

        /** A step that presses a button of the profile (not a pause, not off). */
        boolean isPress() {
            return code >= 0;
        }
    }

    /** Transport "gatt": connection to a paired device, commands are written to its characteristics. */
    static final class Gatt {
        String deviceName = "";     // name prefix of the device (bonded devices first, then a scan)
        String address = "";        // or a fixed address
        String service = "";        // full UUID of the service whose writable characteristics get the commands
    }

    /**
     * A button that is a slider (gatt profiles): the command is the template with {id} replaced by the current value of every slider
     * (two hex digits). Positions 0..positions()-1 are what the user and MCP choose; values[] maps a position to the value
     * that is sent (to skip unreliable steps); without values the value is min + position.
     */
    static final class Slider {
        String id = "";
        int min = 0;
        int max = 255;
        int[] values;               // optional: value for each position
        String template = "";
        String labelFormat = "%d";  // label of a position, e.g. "P%d"

        int positions() {
            return values != null ? values.length : max - min + 1;
        }

        int valueAt(int position) {
            int p = Math.max(0, Math.min(positions() - 1, position));
            return values != null ? values[p] : min + p;
        }

        String label(int position) {
            return String.format(Locale.ROOT, labelFormat, position);
        }
    }

    static final class Btn {
        static final int MAX_STEPS = 20;
        /** Gatt profile: fixed command of this button as hex (null for sliders and macros). */
        String gattHex;
        /** Gatt profile: not null = this button is a slider. */
        Slider slider;
        int code;
        String label;       // empty = show the hex code
        String icon;
        /** Infrared profile: the signal of this button (null for macros and Bluetooth profiles). */
        Ir ir;
        String example;     // optional: what the button is good for (for people and assistants), shown by the MCP tool "buttons"
        /** Not empty = macro: the code is only a name for it, nothing is sent for the code itself; the steps are played one after another. */
        List<Step> macro = new ArrayList<>();

        Btn(int code, String label, String icon) {
            this.code = code;
            this.label = label == null ? "" : label;
            this.icon = icon == null ? "" : icon;
            this.example = "";
        }

        boolean isMacro() {
            return !macro.isEmpty();
        }

        /** Number of steps that press a button (a macro made of pauses and off steps only does nothing). */
        int pressSteps() {
            int n = 0;
            for (Step s : macro) if (s.isPress()) n++;
            return n;
        }

        String caption() {
            return label.isEmpty() ? String.format(Locale.ROOT, "%02x", code) : label;
        }
    }

    static final int FORMAT = 1;
    private static final String[] MODES = {"low_power", "balanced", "low_latency"};
    private static final String[] POWERS = {"ultra_low", "low", "medium", "high"};

    static final String BLE = "ble";
    static final String IR = "ir";
    static final String GATT = "gatt";

    String name = "";
    String description = "";
    /** BLE = sent as Bluetooth LE advertising (payload), IR = sent through the infrared emitter (each button has an Ir signal). */
    String transport = BLE;
    Gatt gatt;
    /** Gatt profile: commands (hex) that switch everything off. */
    List<String> offHex = new ArrayList<>();
    int companyId = 255;
    List<String> serviceUuids = new ArrayList<>();
    boolean connectable = true;
    String mode = "low_latency";
    String txPower = "high";
    int timeoutMs = 3000;
    int repeatMs = 1000;
    Payload payload;
    int offCode = 0;
    /** Off sends no packet, advertising is just stopped (the device switches off by itself). */
    boolean offSilent = false;
    int offSendMs = 2000;
    int autoOffSeconds = 180;
    List<Btn> buttons = new ArrayList<>();

    boolean isIr() {
        return IR.equals(transport);
    }

    boolean isGatt() {
        return GATT.equals(transport);
    }

    boolean isBle() {
        return BLE.equals(transport);
    }

    int advertiseMode() {
        return indexOf(MODES, mode);
    }

    int txLevel() {
        return indexOf(POWERS, txPower);
    }

    List<ParcelUuid> uuids() {
        List<ParcelUuid> out = new ArrayList<>();
        for (String u : serviceUuids) out.add(ParcelUuid.fromString(fullUuid(u)));
        return out;
    }

    /** Throws IllegalArgumentException if the profile cannot provide the packet. */
    byte[] packet(int code) {
        return payload.packet(code);
    }

    boolean hasButton(int code) {
        return button(code) != null;
    }

    /** The button with this code, null if there is none. */
    Btn button(int code) {
        for (Btn b : buttons) if (b.code == code) return b;
        return null;
    }

    /** An unused code for a new infrared key (counted up from 00, below the codes macros use); -1 if there are 200 buttons already. */
    int freeLowCode() {
        for (int c = 0; c < 200; c++) if (!hasButton(c)) return c;
        return -1;
    }

    /** An unused code for a new macro button (counted down from 0xff, never the off code); -1 if every code is taken. */
    int freeCode() {
        for (int c = 255; c >= 0; c--) {
            if (!hasButton(c) && (offSilent || c != offCode)) return c;
        }
        return -1;
    }

    // ---------------------------------------------------------------- read JSON

    static Profile parse(String text) {
        try {
            return parseObject(new JSONObject(text.replaceFirst("^\\uFEFF", "")));
        } catch (JSONException e) {
            throw new IllegalArgumentException("Not valid JSON: " + e.getMessage());
        }
    }

    private static Profile parseObject(JSONObject o) throws JSONException {
        Profile p = new Profile();
        if (o.optInt("format", FORMAT) != FORMAT) throw new IllegalArgumentException("Unknown profile format");
        p.name = o.optString("name", "").trim();
        if (p.name.isEmpty()) throw new IllegalArgumentException("\"name\" is missing");
        p.description = o.optString("description", "");
        p.transport = oneOf(o.optString("transport", BLE), new String[]{BLE, IR, GATT}, "transport");

        if (p.isGatt()) {
            JSONObject g = o.optJSONObject("gatt");
            if (g == null) throw new IllegalArgumentException("\"gatt\" is missing");
            p.gatt = new Gatt();
            p.gatt.deviceName = g.optString("deviceName", "").trim();
            p.gatt.address = g.optString("address", "").trim();
            if (p.gatt.deviceName.isEmpty() && p.gatt.address.isEmpty()) throw new IllegalArgumentException("gatt.deviceName or gatt.address is needed");
            p.gatt.service = fullUuid(g.optString("service", ""));
        }
        if (p.isBle()) {
            JSONObject adv = o.optJSONObject("advertising");
            if (adv == null) throw new IllegalArgumentException("\"advertising\" is missing");
            p.companyId = adv.optInt("companyId", -1);
            if (p.companyId < 0 || p.companyId > 0xffff) throw new IllegalArgumentException("advertising.companyId must be 0-65535");
            JSONArray uu = adv.optJSONArray("serviceUuids");
            if (uu != null) {
                for (int i = 0; i < uu.length(); i++) {
                    String u = uu.getString(i).trim();
                    fullUuid(u);                                    // checks the format
                    p.serviceUuids.add(u);
                }
            }
            p.connectable = adv.optBoolean("connectable", true);
            p.mode = oneOf(adv.optString("mode", "low_latency"), MODES, "advertising.mode");
            p.txPower = oneOf(adv.optString("txPower", "high"), POWERS, "advertising.txPower");
            p.timeoutMs = range(adv.optInt("timeoutMs", 3000), 0, 180000, "advertising.timeoutMs");
            p.repeatMs = range(adv.optInt("repeatMs", 1000), 100, 60000, "advertising.repeatMs");

            JSONObject pl = o.optJSONObject("payload");
            if (pl == null) throw new IllegalArgumentException("\"payload\" is missing");
            p.payload = parsePayload(pl);
        }

        JSONObject off = o.optJSONObject("off");
        if (p.isGatt() && off != null) {
            JSONArray hx = off.optJSONArray("hex");
            if (hx != null) {
                for (int i = 0; i < hx.length(); i++) {
                    String h = hx.getString(i).trim();
                    checkHex(h, "off.hex[" + i + "]");
                    p.offHex.add(h);
                }
            }
        } else if (off != null) {
            p.offSilent = off.optBoolean("silent", false);
            if (!p.offSilent || off.has("code")) p.offCode = code(off.opt("code"), "off.code");
            p.offSendMs = range(off.optInt("sendMs", 2000), 200, 30000, "off.sendMs");
        }
        if (p.isIr() || p.isGatt()) p.offSilent = true;                       // infrared has no off signal: off just stops repeating
        p.autoOffSeconds = range(o.optInt("autoOffSeconds", 180), 5, 3600, "autoOffSeconds");

        JSONArray bs = o.optJSONArray("buttons");
        if (bs != null) {
            for (int i = 0; i < bs.length(); i++) {
                JSONObject b = bs.getJSONObject(i);
                int c = code(b.opt("code"), "buttons[" + i + "].code");
                if (p.hasButton(c)) throw new IllegalArgumentException("Duplicate button: " + String.format("%02x", c));
                Btn btn = new Btn(c, b.optString("label", ""), b.optString("icon", ""));
                btn.example = b.optString("example", "").trim();
                if (p.isGatt()) {
                    String h = b.optString("hex", "").trim();
                    JSONObject sj = b.optJSONObject("slider");
                    if (sj != null) btn.slider = parseSlider(sj, "buttons[" + i + "].slider");
                    else if (!h.isEmpty()) {
                        checkHex(h, "buttons[" + i + "].hex");
                        btn.gattHex = h;
                    }
                }
                JSONObject irJson = b.optJSONObject("ir");
                if (irJson != null) btn.ir = parseIr(irJson, "buttons[" + i + "].ir");
                JSONArray steps = b.optJSONArray("macro");
                if (steps != null) {
                    if (steps.length() > Btn.MAX_STEPS) throw new IllegalArgumentException("buttons[" + i + "].macro: at most " + Btn.MAX_STEPS + " steps");
                    for (int s = 0; s < steps.length(); s++) {
                        Object item = steps.get(s);
                        String where = "buttons[" + i + "].macro[" + s + "]";
                        if (item instanceof JSONObject && ((JSONObject) item).has("offMs")) {
                            btn.macro.add(new Step(Step.OFF, range(((JSONObject) item).optInt("offMs", -1),
                                    Step.MIN_HOLD_MS, Step.MAX_HOLD_MS, where + ".offMs")));
                        } else if (item instanceof JSONObject && ((JSONObject) item).has("pauseMs")) {
                            btn.macro.add(new Step(Step.PAUSE, range(((JSONObject) item).optInt("pauseMs", -1),
                                    Step.MIN_PAUSE_MS, Step.MAX_PAUSE_MS, where + ".pauseMs")));
                        } else if (item instanceof JSONObject) {
                            JSONObject so = (JSONObject) item;
                            btn.macro.add(new Step(code(so.opt("code"), where + ".code"), range(so.optInt("holdMs", Step.DEFAULT_HOLD_MS),
                                    Step.MIN_HOLD_MS, Step.MAX_HOLD_MS, where + ".holdMs")));
                        } else {
                            btn.macro.add(new Step(code(item, where), Step.DEFAULT_HOLD_MS));
                        }
                    }
                }
                p.buttons.add(btn);
            }
            for (Btn b : p.buttons) {                           // a macro plays plain buttons only, no macros inside macros
                if (p.isGatt() && !b.isMacro() && b.gattHex == null && b.slider == null) throw new IllegalArgumentException("Button " + b.caption() + " has no \"hex\" or \"slider\"");
                if (p.isIr() && !b.isMacro() && b.ir == null) throw new IllegalArgumentException("Button " + b.caption() + " has no \"ir\" signal");
                if (b.isMacro() && b.pressSteps() == 0) throw new IllegalArgumentException("Macro " + b.caption() + " has only pauses");
                for (Step s : b.macro) {
                    if (!s.isPress()) continue;
                    Btn target = p.button(s.code);
                    if (target == null) throw new IllegalArgumentException("Macro " + b.caption() + ": step " + String.format("%02x", s.code) + " is not a button");
                    if (target.isMacro()) throw new IllegalArgumentException("Macro " + b.caption() + ": step " + target.caption() + " is itself a macro");
                    if (target.slider != null) throw new IllegalArgumentException("Macro " + b.caption() + ": step " + target.caption() + " is a slider");
                }
            }
        }

        if (p.isGatt()) {
            java.util.Set<String> ids = new java.util.HashSet<>();
            for (Btn b : p.buttons) if (b.slider != null && !ids.add(b.slider.id)) throw new IllegalArgumentException("Duplicate slider id " + b.slider.id);
            for (Btn b : p.buttons) {
                if (b.slider == null) continue;
                String t = b.slider.template;                       // every {name} must be a slider of this profile
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\{([A-Za-z0-9_]+)\\}").matcher(t);
                while (m.find()) if (!ids.contains(m.group(1))) throw new IllegalArgumentException("Slider " + b.slider.id + ": {" + m.group(1) + "} is not a slider id");
                checkHex(expand(t, null), "slider " + b.slider.id + " template");
            }
        }
        if (p.isBle()) {
            // Legacy advertising has 31 bytes: flags 3 + manufacturer data (4 + n) + UUID list (2 + 2 per 16-bit UUID)
            int size = (p.connectable ? 3 : 0) + 4 + maxPacketLength(p.payload);
            int uuid16 = 0;
            int uuid128 = 0;
            for (String u : p.serviceUuids) {
                if (u.length() <= 4) uuid16++;
                else uuid128++;
            }
            if (uuid16 > 0) size += 2 + 2 * uuid16;
            if (uuid128 > 0) size += 2 + 16 * uuid128;
            if (size > 31) throw new IllegalArgumentException("Packet too long for legacy advertising (" + size + " of 31 bytes)");
        }
        return p;
    }

    private static int maxPacketLength(Payload pl) {
        if (!pl.isTable()) return pl.prefix.length + 1 + (pl.crc != null ? 2 : 0);
        int max = 0;
        for (byte[] b : pl.table.values()) max = Math.max(max, b.length);
        return max;
    }

    private static Payload parsePayload(JSONObject pl) throws JSONException {
        String type = pl.optString("type", "template");
        if (type.equals("table")) {
            JSONObject packets = pl.optJSONObject("packets");
            if (packets == null || packets.length() == 0) throw new IllegalArgumentException("payload.packets is missing");
            Map<Integer, byte[]> table = new TreeMap<>();
            Iterator<String> keys = packets.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                byte[] bytes = hex(packets.getString(k), "payload.packets." + k);
                if (bytes.length == 0 || bytes.length > 24) throw new IllegalArgumentException("payload.packets." + k + ": length must be 1-24 bytes");
                table.put(code(k, "payload.packets." + k), bytes);
            }
            return Payload.table(table);
        }
        if (!type.equals("template")) throw new IllegalArgumentException("payload.type must be template or table");
        byte[] prefix = hex(pl.optString("prefix", ""), "payload.prefix");
        int xor = pl.has("xor") ? code(pl.get("xor"), "payload.xor") : 0;
        Payload.Crc crc = null;
        JSONObject c = pl.optJSONObject("crc");
        if (c != null) {
            crc = new Payload.Crc(code16(c.opt("poly"), "payload.crc.poly"), c.has("init") ? code16(c.get("init"), "payload.crc.init") : 0,
                    c.optBoolean("reflected", true), c.optBoolean("swap", false),
                    c.has("xorOut") ? code16(c.get("xorOut"), "payload.crc.xorOut") : 0);
        }
        return Payload.template(prefix, xor, crc);
    }

    private static Slider parseSlider(JSONObject j, String where) throws JSONException {
        Slider s = new Slider();
        s.id = j.optString("id", "").trim();
        if (!s.id.matches("[A-Za-z0-9_]+")) throw new IllegalArgumentException(where + ".id must be letters/digits");
        s.template = j.optString("template", "").trim();
        if (s.template.isEmpty()) throw new IllegalArgumentException(where + ".template is missing");
        s.labelFormat = j.optString("labelFormat", "%d");
        JSONArray v = j.optJSONArray("values");
        if (v != null) {
            if (v.length() < 2 || v.length() > 256) throw new IllegalArgumentException(where + ".values: 2-256 entries");
            s.values = new int[v.length()];
            for (int i = 0; i < s.values.length; i++) s.values[i] = range(v.getInt(i), 0, 255, where + ".values");
        } else {
            s.min = range(j.optInt("min", 0), 0, 255, where + ".min");
            s.max = range(j.optInt("max", 255), s.min + 1, 255, where + ".max");
        }
        try {
            s.label(0);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException(where + ".labelFormat is invalid");
        }
        return s;
    }

    /** Replaces {id} in the template by the two-digit hex value of that slider (0 if unknown). */
    static String expand(String template, Map<String, Integer> values) {
        StringBuilder out = new StringBuilder();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\{([A-Za-z0-9_]+)\\}").matcher(template);
        int last = 0;
        while (m.find()) {
            out.append(template, last, m.start());
            Integer v = values == null ? null : values.get(m.group(1));
            out.append(String.format(Locale.ROOT, "%02x", v == null ? 0 : v));
            last = m.end();
        }
        out.append(template.substring(last));
        return out.toString();
    }

    /** Hex text -> bytes, at most 20 (one GATT write). */
    static byte[] gattBytes(String hex) {
        checkHex(hex, "hex");
        String h = hex.replaceAll("\\s", "");
        byte[] b = new byte[h.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(h.substring(2 * i, 2 * i + 2), 16);
        return b;
    }

    private static void checkHex(String hex, String field) {
        String h = hex.replaceAll("\\s", "");
        if (h.isEmpty() || h.length() % 2 != 0 || h.length() > 40 || !h.matches("[0-9a-fA-F]+"))
            throw new IllegalArgumentException(field + ": not hex or longer than 20 bytes");
    }

    // ---------------------------------------------------------------- write JSON

    String toJson() {
        try {
            JSONObject o = new JSONObject();
            o.put("format", FORMAT);
            o.put("name", name);
            if (!description.isEmpty()) o.put("description", description);
            if (isIr()) o.put("transport", IR);
            if (isGatt()) {
                o.put("transport", GATT);
                JSONObject g = new JSONObject();
                if (!gatt.deviceName.isEmpty()) g.put("deviceName", gatt.deviceName);
                if (!gatt.address.isEmpty()) g.put("address", gatt.address);
                g.put("service", gatt.service);
                o.put("gatt", g);
            }
            if (isBle()) {
                JSONObject adv = new JSONObject();
                adv.put("companyId", companyId);
                adv.put("serviceUuids", new JSONArray(serviceUuids));
                adv.put("connectable", connectable);
                adv.put("mode", mode);
                adv.put("txPower", txPower);
                adv.put("timeoutMs", timeoutMs);
                adv.put("repeatMs", repeatMs);
                o.put("advertising", adv);

                JSONObject pl = new JSONObject();
                if (payload.isTable()) {
                    pl.put("type", "table");
                    JSONObject packets = new JSONObject();
                    for (Map.Entry<Integer, byte[]> e : payload.table.entrySet()) {
                        packets.put(String.format(Locale.ROOT, "%02x", e.getKey()), Payload.hex(e.getValue()));
                    }
                    pl.put("packets", packets);
                } else {
                    pl.put("type", "template");
                    pl.put("prefix", Payload.hex(payload.prefix));
                    pl.put("xor", String.format(Locale.ROOT, "%02x", payload.xor));
                    if (payload.crc != null) {
                        JSONObject c = new JSONObject();
                        c.put("poly", String.format(Locale.ROOT, "%04x", payload.crc.poly));
                        c.put("init", String.format(Locale.ROOT, "%04x", payload.crc.init));
                        c.put("reflected", payload.crc.reflected);
                        c.put("swap", payload.crc.swap);
                        c.put("xorOut", String.format(Locale.ROOT, "%04x", payload.crc.xorOut));
                        pl.put("crc", c);
                    }
                }
                o.put("payload", pl);
            }
            JSONObject offJson = new JSONObject();
            if (isGatt()) offJson.put("hex", new JSONArray(offHex));
            else if (offSilent) offJson.put("silent", true);
            else offJson.put("code", String.format(Locale.ROOT, "%02x", offCode)).put("sendMs", offSendMs);
            o.put("off", offJson);
            o.put("autoOffSeconds", autoOffSeconds);
            JSONArray bs = new JSONArray();
            for (Btn b : buttons) {
                JSONObject j = new JSONObject().put("code", String.format(Locale.ROOT, "%02x", b.code));
                if (!b.label.isEmpty()) j.put("label", b.label);
                if (!b.icon.isEmpty()) j.put("icon", b.icon);
                if (!b.example.isEmpty()) j.put("example", b.example);
                if (b.ir != null) j.put("ir", irJson(b.ir));
                if (b.gattHex != null) j.put("hex", b.gattHex);
                if (b.slider != null) {
                    Slider sl = b.slider;
                    JSONObject sj = new JSONObject().put("id", sl.id).put("template", sl.template).put("labelFormat", sl.labelFormat);
                    if (sl.values != null) {
                        JSONArray va = new JSONArray();
                        for (int v : sl.values) va.put(v);
                        sj.put("values", va);
                    } else {
                        sj.put("min", sl.min).put("max", sl.max);
                    }
                    j.put("slider", sj);
                }
                if (b.isMacro()) {
                    JSONArray steps = new JSONArray();
                    for (Step s : b.macro) {
                        steps.put(s.isPause() ? new JSONObject().put("pauseMs", s.holdMs)
                                : s.isOff() ? new JSONObject().put("offMs", s.holdMs)
                                : new JSONObject().put("code", String.format(Locale.ROOT, "%02x", s.code)).put("holdMs", s.holdMs));
                    }
                    j.put("macro", steps);
                }
                bs.put(j);
            }
            o.put("buttons", bs);
            return o.toString(2);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---------------------------------------------------------------- infrared signals

    private static Ir parseIr(JSONObject j, String where) {
        String protocol = j.optString("protocol", "").trim();
        if (protocol.isEmpty()) throw new IllegalArgumentException(where + ".protocol is missing");
        try {
            if (protocol.equalsIgnoreCase(Ir.RAW)) {
                JSONArray d = j.optJSONArray("data");
                if (d == null) throw new IllegalArgumentException("\"data\" is missing");
                int[] data = new int[d.length()];
                for (int i = 0; i < data.length; i++) data[i] = d.optInt(i, -1);
                return Ir.raw(j.optInt("carrier", 38000), data);
            }
            return Ir.of(protocol, number(j.opt("address"), "address"), number(j.opt("command"), "command"));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(where + ": " + e.getMessage());
        }
    }

    private static JSONObject irJson(Ir ir) throws JSONException {
        JSONObject j = new JSONObject();
        if (ir.isRaw()) {
            j.put("protocol", Ir.RAW).put("carrier", ir.carrierHz);
            JSONArray d = new JSONArray();
            for (int v : ir.data) d.put(v);
            j.put("data", d);
        } else {
            j.put("protocol", ir.protocol)
                    .put("address", String.format(Locale.ROOT, "%02x", ir.address))
                    .put("command", String.format(Locale.ROOT, "%02x", ir.command));
        }
        return j;
    }

    // ---------------------------------------------------------------- helpers

    /** 16-bit, 32-bit or full UUID -> full UUID with the Bluetooth base. */
    static String fullUuid(String u) {
        String s = u.trim().toLowerCase(Locale.ROOT);
        if (s.matches("[0-9a-f]{4}")) return "0000" + s + "-0000-1000-8000-00805f9b34fb";
        if (s.matches("[0-9a-f]{8}")) return s + "-0000-1000-8000-00805f9b34fb";
        if (s.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) return s;
        throw new IllegalArgumentException("Invalid UUID: " + u);
    }

    private static int indexOf(String[] values, String v) {
        for (int i = 0; i < values.length; i++) if (values[i].equals(v)) return i;
        return values.length - 1;
    }

    private static String oneOf(String v, String[] allowed, String field) {
        for (String a : allowed) if (a.equals(v)) return v;
        throw new IllegalArgumentException(field + " must be one of " + String.join(", ", allowed));
    }

    private static int range(int v, int lo, int hi, String field) {
        if (v < lo || v > hi) throw new IllegalArgumentException(field + " must be " + lo + "-" + hi);
        return v;
    }

    /** Hex string ("0b") or number -> 0-255. */
    private static int code(Object v, String field) {
        int n = number(v, field);
        if (n < 0 || n > 255) throw new IllegalArgumentException(field + " must be 00-ff");
        return n;
    }

    private static int code16(Object v, String field) {
        int n = number(v, field);
        if (n < 0 || n > 0xffff) throw new IllegalArgumentException(field + " must be 0000-ffff");
        return n;
    }

    private static int number(Object v, String field) {
        if (v instanceof Number) return ((Number) v).intValue();
        if (v instanceof String) {
            try {
                return Integer.parseInt(((String) v).trim().replaceFirst("^0[xX]", ""), 16);
            } catch (NumberFormatException ignored) {
            }
        }
        throw new IllegalArgumentException(field + " is missing or not a hex number");
    }

    private static byte[] hex(String v, String field) {
        try {
            return Payload.fromHex(v);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(field + ": " + e.getMessage());
        }
    }
}
