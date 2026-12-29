package app.broadcastremote;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.ConsumerIrManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.os.SystemClock;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/**
 * Shared sending logic for the buttons, the sweep and the remote control. Everything that determines sending
 * (company ID, service UUIDs, mode, repeat, packet computation, auto-off) comes from the active profile.
 * Safety: after profile.autoOffSeconds without a new command (neither function nor off) it switches off by itself.
 */
final class Controller {
    interface Listener {
        void onState(String text, int active);
    }

    /** Pseudo code for "off"; what is actually sent is profile.offCode. */
    static final int OFF = -1;
    static final String BT_OFF = "Bluetooth is off - buttons and remote control are locked. Please switch Bluetooth on.";
    static final String NO_PROFILE = "No profile loaded - please load a profile under Setup.";

    private static Controller instance;

    static synchronized Controller get(Context c) {
        if (instance == null) instance = new Controller(c.getApplicationContext());
        return instance;
    }

    private final Context ctx;
    private final Handler timer = new Handler(Looper.getMainLooper());     // repeat, auto-off
    private final Handler commands = new Handler(Looper.getMainLooper());  // commands from other threads
    private final Handler macroTimer = new Handler(Looper.getMainLooper()); // next step of a running macro
    private final ExecutorService irThread = Executors.newSingleThreadExecutor();   // ConsumerIrManager.transmit blocks until the pattern is sent
    private boolean irToggle;                                                  // toggle bit of RC5/RC6, changes with every new press
    private BluetoothLeAdvertiser advertiser;
    private AdvertiseCallback callback;
    private Listener listener;
    private int active = OFF;
    private long autoOffAt = 0;
    private String lastText = "Ready.";
    // gatt transport
    private GattLink link;
    private String linkState = "not connected";
    private String lastRx = "";
    private final Map<String, Integer> sliderValues = new HashMap<>();   // slider id -> value last sent
    private final Map<Integer, Integer> sliderPositions = new HashMap<>(); // button code -> position last set

    private Controller(Context ctx) {
        this.ctx = ctx;
        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                refreshBluetooth();
            }
        };
        IntentFilter filter = new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED);
        if (Build.VERSION.SDK_INT >= 33) {
            ctx.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            ctx.registerReceiver(receiver, filter);
        }
    }

    Profile profile() {
        return ProfileStore.active(ctx);
    }

    void setListener(Listener l) {
        listener = l;
        if (l != null) l.onState(lastText, active);
    }

    boolean isOff() {
        return active == OFF;
    }

    int active() {
        return active;
    }

    /** Seconds left until auto-off, 0 if nothing is running. */
    long autoOffInSeconds() {
        return active == OFF ? 0 : Math.max(0, (autoOffAt - SystemClock.elapsedRealtime() + 999) / 1000);
    }

    static boolean bluetoothOn(Context c) {
        BluetoothAdapter adapter = c.getSystemService(BluetoothManager.class).getAdapter();
        return adapter != null && adapter.isEnabled();
    }

    /** The infrared emitter of this phone; null if there is none. */
    private ConsumerIrManager irManager() {
        ConsumerIrManager m = (ConsumerIrManager) ctx.getSystemService(Context.CONSUMER_IR_SERVICE);
        return m != null && m.hasIrEmitter() ? m : null;
    }

    static boolean irAvailable(Context c) {
        ConsumerIrManager m = (ConsumerIrManager) c.getSystemService(Context.CONSUMER_IR_SERVICE);
        return m != null && m.hasIrEmitter();
    }

    /** Can the profile send right now: Bluetooth on for Bluetooth profiles, an infrared emitter for infrared profiles. */
    static boolean canSend(Context c, Profile p) {
        if (p != null && p.isIr()) return irAvailable(c);
        return bluetoothOn(c);          // advertising and gatt both need Bluetooth
    }

    String describe() {
        Profile p = profile();
        if (p != null && p.isIr()) {
            return "Profile " + p.name + " (infrared): " + (irManager() == null ? "this phone has no infrared emitter"
                    : active == OFF ? "ready" : String.format("sending code 0x%02x", active));
        }
        if (!bluetoothOn(ctx)) return BT_OFF;
        if (p == null) return NO_PROFILE;
        if (p != null && p.isGatt()) {
            StringBuilder sb = new StringBuilder("Profile " + p.name + " (gatt): " + linkState);
            if (active != OFF) sb.append(String.format(", active, auto-off in %d s", autoOffInSeconds()));
            if (!sliderPositions.isEmpty()) {
                sb.append("; sliders:");
                for (Profile.Btn b : p.buttons) {
                    Integer pos = b.slider == null ? null : sliderPositions.get(b.code);
                    if (pos != null) sb.append(' ').append(b.caption()).append('=').append(b.slider.label(pos));
                }
            }
            if (!lastRx.isEmpty()) sb.append("; last reply: ").append(lastRx);
            return sb.toString();
        }
        String head = "Profile " + p.name + ": ";
        return head + (active == OFF ? "off"
                : String.format("active: code 0x%02x, auto-off in %d s", active, autoOffInSeconds()));
    }

    /** With Bluetooth off: stop everything and report it; clear the message when it is switched on again. */
    void refreshBluetooth() {
        Profile current = profile();
        if (!bluetoothOn(ctx) && !(current != null && current.isIr())) {      // infrared does not need Bluetooth
            timer.removeCallbacksAndMessages(null);
            macroTimer.removeCallbacksAndMessages(null);
            resetGatt();
            advertiser = null;
            callback = null;
            active = OFF;
            autoOffAt = 0;
            report(BT_OFF);
        } else if (BT_OFF.equals(lastText)) {
            report("Ready.");
        }
    }

    /** Callable from any thread. */
    String sendSync(final int code, final String source) {
        if (Looper.myLooper() == Looper.getMainLooper()) return send(code, source);
        FutureTask<String> task = new FutureTask<>(() -> send(code, source));
        commands.post(task);
        try {
            return task.get(4, TimeUnit.SECONDS);
        } catch (Exception e) {
            return "Error: " + e;
        }
    }

    /**
     * Main thread only. OFF or the profile's off code = off (sent briefly), anything else is repeated.
     * The code of a macro button plays its steps (each step is sent for its hold time), then off. Every other command stops a macro.
     */
    String send(int code, String source) {
        return send(code, source, false);
    }

    private String send(int code, String source, boolean fromMacro) {
        if (!fromMacro) macroTimer.removeCallbacksAndMessages(null);
        timer.removeCallbacksAndMessages(null);
        final Profile p = profile();
        if (p == null) return "Error: " + NO_PROFILE;
        Profile.Btn macro = fromMacro ? null : p.button(code);
        if (macro != null && macro.isMacro()) return playStep(p, macro, 0, source);
        if (!p.isGatt() && link != null) resetGatt();          // another kind of profile: let go of the device
        if (p.isIr()) return sendIr(p, code, source, fromMacro);
        if (p.isGatt()) return sendGatt(p, code, source);
        BluetoothAdapter adapter = ctx.getSystemService(BluetoothManager.class).getAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            refreshBluetooth();
            return "Error: " + BT_OFF;
        }
        advertiser = adapter.getBluetoothLeAdvertiser();
        if (advertiser == null) return fail("This phone cannot do BLE advertising.");
        final boolean off = code == OFF || (!p.offSilent && code == p.offCode);
        if (off && p.offSilent) {
            stopAdvertising();
            active = OFF;
            autoOffAt = 0;
            return report("OFF  ->  sending stopped (this profile sends no packet for off)  [" + source + "]");
        }
        final int data = off ? p.offCode : code;
        byte[] packet;
        try {
            packet = p.packet(data);
        } catch (IllegalArgumentException e) {
            return fail(e.getMessage());
        }
        String err = burst(p, packet);
        if (err != null) return fail(err);
        if (off) {
            active = OFF;
            autoOffAt = 0;
            timer.postDelayed(() -> {
                stopAdvertising();
                report("Ready.");
            }, p.offSendMs);
        } else {
            active = code;
            autoOffAt = SystemClock.elapsedRealtime() + p.autoOffSeconds * 1000L;
            timer.postDelayed(new Repeat(p, packet), p.repeatMs);
            timer.postDelayed(() -> {
                send(OFF, "auto");
                report("Auto-off: " + p.autoOffSeconds + " s without a new command.");
            }, p.autoOffSeconds * 1000L);
        }
        return report((off ? "OFF" : String.format("Code 0x%02x", code))
                + "  ->  " + hexSpaced(packet) + "  [" + source + "]");
    }

    // ---------------------------------------------------------------- gatt (paired device that accepts commands)

    private void resetGatt() {
        if (link != null) link.disconnect();
        link = null;
        sliderValues.clear();
        sliderPositions.clear();
        linkState = "not connected";
        lastRx = "";
    }

    private GattLink link() {
        if (link == null) {
            link = new GattLink(ctx, new GattLink.Listener() {
                @Override public void onLinkState(String text) {
                    linkState = text;
                    report(describe());
                }

                @Override public void onRx(byte[] data) {
                    String h = hexSpaced(data).replace(" ", "");
                    lastRx = h.startsWith("a000") && h.length() >= 12
                            ? h + " (firmware " + h.substring(8, 10) + "." + h.substring(6, 8) + ", battery " + Integer.parseInt(h.substring(10, 12), 16) + "%)"
                            : h;
                    report(describe());
                }
            });
        }
        return link;
    }

    private String sendGatt(final Profile p, int code, String source) {
        if (!bluetoothOn(ctx)) {
            refreshBluetooth();
            return "Error: " + BT_OFF;
        }
        if (code == OFF) return gattOff(p, source);
        Profile.Btn b = p.button(code);
        if (b == null) return fail(String.format("No button with code %02x.", code));
        if (b.slider != null) return fail(String.format("Button %s is a slider: set a position (tool set), do not press it.", b.caption()));
        if (b.gattHex == null) return fail(String.format("Button %s has no command.", b.caption()));
        link().send(p.gatt, Profile.gattBytes(b.gattHex));
        armGattAutoOff(p);
        return report("GATT " + b.caption() + "  ->  " + b.gattHex + "  [" + source + "]");
    }

    /** Main thread. Sets the slider of the button to a position (0 = off). Values are clamped to the slider's range. */
    String setSlider(int code, int position, String source) {
        macroTimer.removeCallbacksAndMessages(null);
        Profile p = profile();
        if (p == null) return "Error: " + NO_PROFILE;
        if (!p.isGatt()) return "Error: the active profile has no sliders.";
        Profile.Btn b = p.button(code);
        if (b == null || b.slider == null) return String.format("Error: code %02x is not a slider (see buttons).", code);
        if (!bluetoothOn(ctx)) {
            refreshBluetooth();
            return "Error: " + BT_OFF;
        }
        Profile.Slider s = b.slider;
        int pos = Math.max(0, Math.min(s.positions() - 1, position));
        sliderValues.put(s.id, s.valueAt(pos));
        sliderPositions.put(code, pos);
        String hex = Profile.expand(s.template, sliderValues);
        link().send(p.gatt, Profile.gattBytes(hex));
        boolean any = false;
        for (Integer v : sliderPositions.values()) if (v != null && v > 0) any = true;
        active = any ? code : OFF;
        if (any) armGattAutoOff(p);
        else {
            timer.removeCallbacksAndMessages(null);
            autoOffAt = 0;
        }
        return report(String.format(Locale.ROOT, "%s = %s (value %d)  ->  %s  [%s]", b.caption(), s.label(pos), s.valueAt(pos), hex, source));
    }

    String setSync(final int code, final int position, final String source) {
        if (Looper.myLooper() == Looper.getMainLooper()) return setSlider(code, position, source);
        FutureTask<String> task = new FutureTask<>(() -> setSlider(code, position, source));
        commands.post(task);
        try {
            return task.get(4, TimeUnit.SECONDS);
        } catch (Exception e) {
            return "Error: " + e;
        }
    }

    /** Position the slider of this button was last set to (0 if never). */
    int sliderPosition(int code) {
        Integer v = sliderPositions.get(code);
        return v == null ? 0 : v;
    }

    private String gattOff(Profile p, String source) {
        timer.removeCallbacksAndMessages(null);
        sliderValues.clear();
        sliderPositions.clear();
        active = OFF;
        autoOffAt = 0;
        if (link == null || !link.isReady()) return report("OFF  ->  device not connected, nothing to send  [" + source + "]");
        for (String h : p.offHex) link().send(p.gatt, Profile.gattBytes(h));
        return report("OFF  ->  " + (p.offHex.isEmpty() ? "nothing" : p.offHex.toString()) + "  [" + source + "]");
    }

    private void armGattAutoOff(final Profile p) {
        timer.removeCallbacksAndMessages(null);
        autoOffAt = SystemClock.elapsedRealtime() + p.autoOffSeconds * 1000L;
        timer.postDelayed(() -> {
            send(OFF, "auto");
            report("Auto-off: " + p.autoOffSeconds + " s without a new command.");
        }, p.autoOffSeconds * 1000L);
    }

    /**
     * Infrared: one press sends the signal once. Inside a macro step the key is "held" for the step time (NEC repeat frames,
     * other protocols send the frame again). OFF just stops repeating.
     */
    private String sendIr(final Profile p, int code, String source, boolean fromMacro) {
        if (code == OFF || code == p.offCode && !p.offSilent) {
            active = OFF;
            autoOffAt = 0;
            return report("OFF  ->  nothing more is sent (infrared)  [" + source + "]");
        }
        final ConsumerIrManager ir = irManager();
        if (ir == null) return fail("This phone has no infrared emitter.");
        Profile.Btn b = p.button(code);
        if (b == null || b.ir == null) return fail(String.format("No infrared signal for code %02x.", code));
        irToggle = !irToggle;
        final Ir signal = b.ir;
        final boolean toggle = irToggle;
        transmit(ir, signal.carrierHz, signal.pattern(toggle));
        if (fromMacro) {
            active = code;
            autoOffAt = 0;
            timer.postDelayed(new IrRepeat(ir, signal, toggle), signal.repeatPeriodMs());
        } else {
            active = OFF;
        }
        return report("IR " + b.caption() + "  ->  " + signal.describe() + "  [" + source + "]");
    }

    private void transmit(final ConsumerIrManager ir, final int carrierHz, final int[] pattern) {
        irThread.execute(() -> {
            try {
                ir.transmit(carrierHz, pattern);
            } catch (RuntimeException e) {
                timer.post(() -> report("Error: infrared sending failed: " + e.getMessage()));
            }
        });
    }

    private final class IrRepeat implements Runnable {
        private final ConsumerIrManager ir;
        private final Ir signal;
        private final boolean toggle;

        IrRepeat(ConsumerIrManager ir, Ir signal, boolean toggle) {
            this.ir = ir;
            this.signal = signal;
            this.toggle = toggle;
        }

        @Override
        public void run() {
            transmit(ir, signal.carrierHz, signal.repeatPattern(toggle));
            timer.postDelayed(this, signal.repeatPeriodMs());
        }
    }

    /** Sends step `index` of the macro now and schedules the next one (or off after the last). */
    private String playStep(final Profile p, final Profile.Btn macro, final int index, final String source) {
        Profile.Step step = macro.macro.get(index);
        int total = macro.macro.size();
        String result;
        if (step.isPause()) {
            timer.removeCallbacksAndMessages(null);     // stop repeating the previous code: nothing is sent during a pause
            stopAdvertising();
            active = OFF;
            autoOffAt = 0;
            result = report(String.format(java.util.Locale.ROOT, "Macro %s %d/%d: pause %.1f s  [%s]",
                    macro.caption(), index + 1, total, step.holdMs / 1000.0, source));
        } else if (step.isOff()) {
            result = send(OFF, "macro " + macro.caption() + " " + (index + 1) + "/" + total + " off [" + source + "]", true);
        } else {
            result = send(step.code, "macro " + macro.caption() + " " + (index + 1) + "/" + total + " [" + source + "]", true);
        }
        if (result.startsWith("Error")) return result;   // fail() already stopped everything
        macroTimer.postDelayed(() -> {
            if (index + 1 < total) playStep(p, macro, index + 1, source);
            else send(OFF, "macro " + macro.caption() + " done", true);
        }, step.holdMs);
        return result;
    }

    private final class Repeat implements Runnable {
        private final Profile profile;
        private final byte[] packet;

        Repeat(Profile profile, byte[] packet) {
            this.profile = profile;
            this.packet = packet;
        }

        @Override
        public void run() {
            if (!bluetoothOn(ctx)) {
                refreshBluetooth();
                return;
            }
            String err = burst(profile, packet);
            if (err != null) {
                fail(err);
                return;
            }
            timer.postDelayed(this, profile.repeatMs);
        }
    }

    private String burst(Profile p, byte[] packet) {
        stopAdvertising();
        AdvertiseSettings settings = new AdvertiseSettings.Builder()
                .setAdvertiseMode(p.advertiseMode())
                .setTxPowerLevel(p.txLevel())
                .setConnectable(p.connectable)
                .setTimeout(p.timeoutMs)
                .build();
        AdvertiseData.Builder data = new AdvertiseData.Builder()
                .setIncludeDeviceName(false)
                .addManufacturerData(p.companyId, packet);
        for (ParcelUuid u : p.uuids()) data.addServiceUuid(u);
        callback = new AdvertiseCallback() {
            @Override
            public void onStartFailure(final int errorCode) {
                timer.post(() -> report("Sending failed, error " + errorCode));
            }
        };
        try {
            advertiser.startAdvertising(settings, data.build(), callback);
        } catch (SecurityException e) {
            return "Permission missing (Bluetooth: nearby devices).";
        } catch (IllegalStateException | IllegalArgumentException e) {
            return "Bluetooth is not ready or the profile is invalid: " + e.getMessage();
        }
        return null;
    }

    private void stopAdvertising() {
        if (advertiser != null && callback != null) {
            try {
                advertiser.stopAdvertising(callback);
            } catch (SecurityException | IllegalStateException ignored) {
            }
        }
        callback = null;
    }

    static String hexSpaced(byte[] b) {
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(String.format("%02x ", x));
        return s.toString().trim();
    }

    private String fail(String text) {
        active = OFF;
        autoOffAt = 0;
        return report("Error: " + text);
    }

    private String report(String text) {
        lastText = text;
        if (listener != null) listener.onState(text, active);
        return text;
    }
}
