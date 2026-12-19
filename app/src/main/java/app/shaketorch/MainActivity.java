package app.shaketorch;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.hardware.camera2.CameraManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

/** Settings screen: start/stop the shake listener and tweak its behaviour. */
public class MainActivity extends Activity {

    private static final String[] SENSITIVITY_NAMES = {"Low (hard shake)", "Medium", "High (light shake)"};

    private SharedPreferences prefs;
    private TextView status;
    private Button toggle;
    private boolean hasTorch;
    private final Handler handler = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(ShakeService.PREFS, MODE_PRIVATE);
        hasTorch = ShakeService.findTorchCamera(
                (CameraManager) getSystemService(Context.CAMERA_SERVICE)) != null;

        int pad = dp(20);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("Shake to toggle the flashlight");
        title.setTextSize(22);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        TextView help = new TextView(this);
        help.setText("Turn it on, then move the phone quickly left and right (each direction "
                + "counts as one movement) to switch the flashlight on or off. It keeps "
                + "working while you use other apps.");
        help.setPadding(0, dp(8), 0, dp(16));
        root.addView(help);

        status = new TextView(this);
        status.setTextSize(16);
        status.setPadding(0, 0, 0, dp(12));
        root.addView(status);

        toggle = new Button(this);
        toggle.setOnClickListener(v -> {
            if (ShakeService.running) {
                ShakeService.turnedOffByUser(this);
                stopService(new Intent(this, ShakeService.class));
            } else {
                prefs.edit().putBoolean(ShakeService.KEY_ENABLED, true).apply();
                ShakeService.start(this);
            }
            // The service updates its state asynchronously.
            handler.postDelayed(this::refresh, 300);
        });
        root.addView(toggle, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Number of left/right movements
        final TextView movesLabel = new TextView(this);
        movesLabel.setPadding(0, dp(24), 0, dp(4));
        root.addView(movesLabel);
        SeekBar movesBar = new SeekBar(this);
        movesBar.setMax(ShakeService.MAX_MOVES - ShakeService.MIN_MOVES);
        int moves = Math.max(ShakeService.MIN_MOVES, Math.min(ShakeService.MAX_MOVES,
                prefs.getInt(ShakeService.KEY_MOVES, ShakeService.DEFAULT_MOVES)));
        movesBar.setProgress(moves - ShakeService.MIN_MOVES);
        movesLabel.setText(movesText(moves));
        movesBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                movesLabel.setText(movesText(progress + ShakeService.MIN_MOVES));
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                // Save once the user lets go, so the service restarts only once.
                prefs.edit().putInt(ShakeService.KEY_MOVES,
                        seekBar.getProgress() + ShakeService.MIN_MOVES).apply();
                restartIfRunning();
            }
        });
        root.addView(movesBar);

        // Sensitivity
        final TextView sensLabel = new TextView(this);
        sensLabel.setPadding(0, dp(24), 0, dp(4));
        root.addView(sensLabel);
        SeekBar sens = new SeekBar(this);
        sens.setMax(2);
        int level = prefs.getInt(ShakeService.KEY_SENSITIVITY, 1);
        sens.setProgress(level);
        sensLabel.setText("Sensitivity: " + SENSITIVITY_NAMES[level]);
        sens.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                sensLabel.setText("Sensitivity: " + SENSITIVITY_NAMES[progress]);
                prefs.edit().putInt(ShakeService.KEY_SENSITIVITY, progress).apply();
                restartIfRunning();
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
            }
        });
        root.addView(sens);

        // Screen-off option
        Switch screenOff = new Switch(this);
        screenOff.setText("Also work when the screen is off (uses more battery)");
        screenOff.setPadding(0, dp(24), 0, 0);
        screenOff.setChecked(prefs.getBoolean(ShakeService.KEY_SCREEN_OFF, false));
        screenOff.setOnCheckedChangeListener((b, checked) -> {
            prefs.edit().putBoolean(ShakeService.KEY_SCREEN_OFF, checked).apply();
            restartIfRunning();
        });
        root.addView(screenOff);

        // Buzz every 20 seconds while the flashlight is on
        Switch buzz = new Switch(this);
        buzz.setText("Short vibration every 20 seconds while the flashlight is on");
        buzz.setPadding(0, dp(16), 0, 0);
        buzz.setChecked(prefs.getBoolean(ShakeService.KEY_TORCH_BUZZ, true));
        buzz.setOnCheckedChangeListener((b, checked) -> {
            prefs.edit().putBoolean(ShakeService.KEY_TORCH_BUZZ, checked).apply();
            restartIfRunning();
        });
        root.addView(buzz);

        // Vibration strength
        final boolean strengthSupported = ShakeService.canSetStrength(this);
        final TextView strengthLabel = new TextView(this);
        strengthLabel.setPadding(0, dp(24), 0, dp(4));
        root.addView(strengthLabel);
        SeekBar strengthBar = new SeekBar(this);
        strengthBar.setMax(ShakeService.MAX_VIB_STRENGTH - ShakeService.MIN_VIB_STRENGTH);
        int strength = ShakeService.vibStrength(prefs);
        strengthBar.setProgress(strength - ShakeService.MIN_VIB_STRENGTH);
        strengthLabel.setText(strengthText(strength, strengthSupported));
        strengthBar.setEnabled(strengthSupported);
        strengthBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                strengthLabel.setText(strengthText(progress + ShakeService.MIN_VIB_STRENGTH, true));
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                prefs.edit().putInt(ShakeService.KEY_VIB_STRENGTH,
                        seekBar.getProgress() + ShakeService.MIN_VIB_STRENGTH).apply();
                restartIfRunning();
            }
        });
        root.addView(strengthBar);

        // Vibration duration
        final TextView durationLabel = new TextView(this);
        durationLabel.setPadding(0, dp(16), 0, dp(4));
        root.addView(durationLabel);
        SeekBar durationBar = new SeekBar(this);
        durationBar.setMax((ShakeService.MAX_VIB_DURATION - ShakeService.MIN_VIB_DURATION)
                / ShakeService.VIB_DURATION_STEP);
        int duration = ShakeService.vibDuration(prefs);
        durationBar.setProgress((duration - ShakeService.MIN_VIB_DURATION) / ShakeService.VIB_DURATION_STEP);
        durationLabel.setText(durationText(duration));
        durationBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                durationLabel.setText(durationText(progressToDuration(progress)));
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                prefs.edit().putInt(ShakeService.KEY_VIB_DURATION,
                        progressToDuration(seekBar.getProgress())).apply();
                restartIfRunning();
            }
        });
        root.addView(durationBar);

        // Try the current vibration settings
        Button testVib = new Button(this);
        testVib.setText("Test vibration");
        testVib.setOnClickListener(v -> ShakeService.vibrate(this,
                progressToDuration(durationBar.getProgress()),
                strengthBar.getProgress() + ShakeService.MIN_VIB_STRENGTH));
        root.addView(testVib, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Turn listening back on 1 hour after it was turned off
        Switch autoResume = new Switch(this);
        autoResume.setText("Turn listening back on 1 hour after I turn it off");
        autoResume.setPadding(0, dp(16), 0, 0);
        autoResume.setChecked(prefs.getBoolean(ShakeService.KEY_AUTO_RESUME, true));
        autoResume.setOnCheckedChangeListener((b, checked) -> {
            prefs.edit().putBoolean(ShakeService.KEY_AUTO_RESUME, checked).apply();
            if (!checked) ShakeService.cancelResume(this);
            refresh();
        });
        root.addView(autoResume);

        // Start on boot
        Switch boot = new Switch(this);
        boot.setText("Start automatically when the phone boots");
        boot.setPadding(0, dp(16), 0, 0);
        boot.setChecked(prefs.getBoolean(ShakeService.KEY_BOOT, false));
        boot.setOnCheckedChangeListener((b, checked) ->
                prefs.edit().putBoolean(ShakeService.KEY_BOOT, checked).apply());
        root.addView(boot);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(root);
        setContentView(scroll);

        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Listening should be on but isn't (e.g. the 1-hour alarm couldn't start it,
        // or the system stopped it): start it now that the app is open.
        if (hasTorch && !ShakeService.running
                && prefs.getBoolean(ShakeService.KEY_ENABLED, false)) {
            ShakeService.start(this);
            handler.postDelayed(this::refresh, 300);
        }
        refresh();
    }

    private void restartIfRunning() {
        if (ShakeService.running) ShakeService.start(this);
    }

    private void refresh() {
        if (!hasTorch) {
            status.setText("This phone has no flashlight.");
            toggle.setEnabled(false);
            toggle.setText("Not available");
            return;
        }
        boolean on = ShakeService.running;
        long resumeAt = prefs.getLong(ShakeService.KEY_RESUME_AT, 0);
        if (on) {
            status.setText("Status: listening for shakes");
        } else if (resumeAt > System.currentTimeMillis()) {
            status.setText("Status: off – turns back on at "
                    + android.text.format.DateFormat.getTimeFormat(this).format(new java.util.Date(resumeAt)));
        } else {
            status.setText("Status: off");
        }
        status.setGravity(Gravity.START);
        toggle.setText(on ? "Turn off" : "Turn on");
    }

    private static int progressToDuration(int progress) {
        return ShakeService.MIN_VIB_DURATION + progress * ShakeService.VIB_DURATION_STEP;
    }

    private static String durationText(int ms) {
        return "Vibration length: " + ms + " ms";
    }

    private static String strengthText(int level, boolean supported) {
        if (!supported) return "Vibration strength: not adjustable on this phone";
        return "Vibration strength: " + level + " / " + ShakeService.MAX_VIB_STRENGTH;
    }

    private static String movesText(int moves) {
        return "Left-right movements needed: " + moves
                + " (" + (moves / 2) + (moves % 2 == 0 ? "" : ".5") + " back-and-forth)";
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
