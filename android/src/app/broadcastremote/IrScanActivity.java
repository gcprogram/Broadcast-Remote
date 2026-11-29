package app.broadcastremote;

import android.app.Activity;
import android.app.AlertDialog;
import android.hardware.ConsumerIrManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Find a key that is missing in a remote by trying commands: the manufacturer's devices mostly share the protocol and the address
 * (for example NEC address 04 for LG), only the command of a key differs. The commands are sent one after the other (by hand or
 * automatically); when the device reacts the key gets a name and is added to the active infrared profile.
 */
public class IrScanActivity extends Activity {
    private static final long[] SPEEDS_MS = {500, 1000, 2000};

    private Profile profile;
    private final Map<String, Ir> families = new LinkedHashMap<>();     // "NEC, address 04" -> a signal of that family
    private final List<String> familyNames = new ArrayList<>();
    private Ir base;
    private int command;                                                // the command sent last / shown
    private boolean sentAny;
    private boolean auto;
    private int speed = 1;
    private int added;

    private final ExecutorService irThread = Executors.newSingleThreadExecutor();
    private final Handler timer = new Handler(Looper.getMainLooper());
    private TextView commandView;
    private TextView positionView;
    private TextView noteView;
    private EditText startField;
    private Button autoButton;
    private Button speedButton;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        profile = Controller.get(this).profile();
        if (profile == null || !profile.isIr()) {
            Toast.makeText(this, "Please choose an infrared profile first", Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        for (Profile.Btn b : profile.buttons) {
            if (b.ir == null || b.ir.isRaw()) continue;
            String key = b.ir.protocol + ", address " + String.format(Locale.ROOT, "%02x", b.ir.address);
            if (!families.containsKey(key)) {
                families.put(key, b.ir);
                familyNames.add(key);
            }
        }
        if (families.isEmpty()) {
            Toast.makeText(this, "This profile has no key with a known protocol and address to start from", Toast.LENGTH_LONG).show();
            finish();
            return;
        }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(Ui.dp(this, 16), Ui.dp(this, 24), Ui.dp(this, 16), Ui.dp(this, 16));

        TextView help = new TextView(this);
        help.setText("Finds a missing key of \"" + profile.name + "\": the commands of one protocol and address are sent one after the other. "
                + "Aim the phone at the device. When it reacts, tap \"It reacted\" and name the key.");
        help.setTextSize(13);
        root.addView(help);

        Spinner family = new Spinner(this);
        family.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, familyNames));
        family.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                Ir chosen = families.get(familyNames.get(position));
                if (base != null && chosen.protocol.equals(base.protocol) && chosen.address == base.address) return;
                stopAuto();
                base = chosen;
                sentAny = false;
                command = 0;
                showCommand();
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
        root.addView(family);

        LinearLayout startRow = new LinearLayout(this);
        startRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView startLabel = new TextView(this);
        startLabel.setText("Start at command (hex): ");
        startLabel.setTextSize(13);
        startRow.addView(startLabel);
        startField = new EditText(this);
        startField.setText("00");
        startField.setSingleLine(true);
        startField.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        startRow.addView(startField, new LinearLayout.LayoutParams(Ui.dp(this, 70), LinearLayout.LayoutParams.WRAP_CONTENT));
        startRow.addView(Ui.button(this, "Go", v -> {
            stopAuto();
            try {
                int c = Integer.parseInt(startField.getText().toString().trim().replaceFirst("^0[xX]", ""), 16);
                if (c < 0 || c > max()) throw new NumberFormatException();
                send(c);
            } catch (NumberFormatException e) {
                Toast.makeText(this, "Please enter hex 00-" + String.format(Locale.ROOT, "%02x", max()), Toast.LENGTH_SHORT).show();
            }
        }));
        root.addView(startRow);

        commandView = new TextView(this);
        commandView.setTextSize(30);
        commandView.setGravity(Gravity.CENTER);
        commandView.setPadding(0, Ui.dp(this, 20), 0, Ui.dp(this, 2));
        root.addView(commandView);
        positionView = new TextView(this);
        positionView.setTextSize(13);
        positionView.setGravity(Gravity.CENTER);
        positionView.setPadding(0, 0, 0, Ui.dp(this, 16));
        root.addView(positionView);

        LinearLayout nav = new LinearLayout(this);
        nav.addView(Ui.button(this, "◀ Previous", v -> step(-1)));
        nav.addView(Ui.button(this, "Send again", v -> {
            if (sentAny) send(command);
        }));
        nav.addView(Ui.button(this, "Next ▶", v -> step(1)));
        root.addView(nav);

        LinearLayout autoRow = new LinearLayout(this);
        autoButton = Ui.button(this, "", v -> toggleAuto());
        speedButton = Ui.button(this, "", v -> {
            speed = (speed + 1) % SPEEDS_MS.length;
            updateButtons();
        });
        autoRow.addView(autoButton);
        autoRow.addView(speedButton);
        root.addView(autoRow);

        Button reacted = Ui.button(this, "It reacted!", v -> reacted());
        reacted.setTextSize(18);
        root.addView(reacted, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(this, 64)));

        noteView = new TextView(this);
        noteView.setTextSize(13);
        noteView.setPadding(0, Ui.dp(this, 12), 0, 0);
        root.addView(noteView);
        setContentView(root);
        updateButtons();
        if (!Controller.irAvailable(this)) noteView.setText("This phone has no infrared emitter: nothing can be sent.");
        base = families.get(familyNames.get(0));
        showCommand();
    }

    @Override
    protected void onPause() {
        super.onPause();
        stopAuto();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        timer.removeCallbacksAndMessages(null);
        irThread.shutdownNow();
    }

    private int max() {
        return (int) Ir.scanMax(base.protocol);
    }

    private void showCommand() {
        commandView.setText(sentAny ? String.format(Locale.ROOT, "%02x", command) : "--");
        positionView.setText(base.protocol + ", address " + String.format(Locale.ROOT, "%02x", base.address)
                + (sentAny ? "   (" + (command + 1) + " of " + (max() + 1) + ")" : "   (nothing sent yet)"));
    }

    private void updateButtons() {
        autoButton.setText(auto ? "■ Stop automatic" : "▶ Automatic");
        speedButton.setText("every " + (SPEEDS_MS[speed] / 1000.0) + " s");
    }

    private void toggleAuto() {
        if (auto) {
            stopAuto();
            return;
        }
        auto = true;
        updateButtons();
        step(1, true);
    }

    private void stopAuto() {
        auto = false;
        timer.removeCallbacksAndMessages(null);
        if (autoButton != null) updateButtons();
    }

    private void step(int delta) {
        stopAuto();
        step(delta, false);
    }

    private void step(int delta, boolean keepAuto) {
        int next = sentAny ? command + delta : (delta > 0 ? parseStart() : max());
        if (next < 0 || next > max()) {
            stopAuto();
            noteView.setText(next < 0 ? "This is the first command." : "That was the last command.");
            return;
        }
        send(next);
        if (keepAuto && auto) timer.postDelayed(() -> step(1, true), SPEEDS_MS[speed]);
    }

    private int parseStart() {
        try {
            int c = Integer.parseInt(startField.getText().toString().trim().replaceFirst("^0[xX]", ""), 16);
            return c < 0 || c > max() ? 0 : c;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private void send(int c) {
        command = c;
        sentAny = true;
        showCommand();
        final Ir signal;
        try {
            signal = base.withScanCommand(c);
        } catch (IllegalArgumentException e) {
            noteView.setText(e.getMessage());
            return;
        }
        final ConsumerIrManager m = (ConsumerIrManager) getSystemService(CONSUMER_IR_SERVICE);
        if (m == null || !m.hasIrEmitter()) return;
        irThread.execute(() -> {
            try {
                m.transmit(signal.carrierHz, signal.pattern(false));
            } catch (RuntimeException e) {
                timer.post(() -> noteView.setText("Infrared sending failed: " + e.getMessage()));
            }
        });
    }

    private void reacted() {
        boolean wasAuto = auto;
        stopAuto();
        if (!sentAny) return;
        // the device may take a moment to react: after an automatic run the command before may be the right one
        if (wasAuto && command > 0) {
            final int now = command;
            final String[] items = {String.format(Locale.ROOT, "%02x (the last one sent)", now), String.format(Locale.ROOT, "%02x (the one before)", now - 1)};
            new AlertDialog.Builder(this).setTitle("Which command reacted?")
                    .setItems(items, (d, which) -> name(which == 0 ? now : now - 1))
                    .setNegativeButton("Cancel", null).show();
            return;
        }
        name(command);
    }

    /** Asks for the name of the key and adds it to the profile. */
    private void name(final int c) {
        final Ir signal;
        try {
            signal = base.withScanCommand(c);
        } catch (IllegalArgumentException e) {
            return;
        }
        for (Profile.Btn b : profile.buttons) {
            if (b.ir != null && b.ir.protocol.equals(signal.protocol) && b.ir.address == signal.address && b.ir.command == signal.command) {
                Toast.makeText(this, "That key exists already: " + b.caption(), Toast.LENGTH_LONG).show();
                return;
            }
        }
        send(c);                                                            // so the device shows it once more
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(Ui.dp(this, 20), Ui.dp(this, 8), Ui.dp(this, 20), 0);
        final EditText input = new EditText(this);
        input.setHint("Name of the key (for example Input)");
        input.setSingleLine(true);
        box.addView(input);
        new AlertDialog.Builder(this).setTitle("Command " + String.format(Locale.ROOT, "%02x", c))
                .setView(box)
                .setPositiveButton("Add key", (d, w) -> addKey(input.getText().toString().trim(), signal))
                .setNegativeButton("Cancel", null).show();
    }

    private void addKey(String name, Ir signal) {
        if (name.isEmpty()) {
            Toast.makeText(this, "The name is empty", Toast.LENGTH_SHORT).show();
            return;
        }
        String label = name.replaceAll("\\s+", "_");
        for (Profile.Btn b : profile.buttons) {
            if (b.label.equalsIgnoreCase(label)) {
                Toast.makeText(this, "A key named " + label + " exists already", Toast.LENGTH_LONG).show();
                return;
            }
        }
        int code = profile.freeLowCode();
        if (code < 0) {
            Toast.makeText(this, "The profile has too many buttons", Toast.LENGTH_LONG).show();
            return;
        }
        Profile.Btn b = new Profile.Btn(code, label, "");
        b.ir = signal;
        profile.buttons.add(b);
        ProfileStore.saveActive(this, profile);
        added++;
        noteView.setText("Added: " + label + "  (" + added + " added in this search). Go on or leave with Back.");
    }
}
