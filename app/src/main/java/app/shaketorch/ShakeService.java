package app.shaketorch;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;

/**
 * Foreground service that listens to the accelerometer and toggles the
 * flashlight when the phone is moved left and right a set number of times.
 * While the flashlight is on it gives a short buzz every 20 seconds.
 */
public class ShakeService extends Service implements SensorEventListener {

    public static final String ACTION_STOP = "app.shaketorch.action.STOP";
    /** Sent by the alarm that turns listening back on after the user turned it off. */
    public static final String ACTION_RESUME = "app.shaketorch.action.RESUME";

    /** Turn listening back on automatically some time after the user turned it off. */
    public static final String KEY_AUTO_RESUME = "auto_resume";
    /** Wall-clock time (ms) when listening will be turned back on; 0 = not scheduled. */
    public static final String KEY_RESUME_AT = "resume_at";
    /** Buzz every BUZZ_INTERVAL_MS while the flashlight is on. */
    public static final String KEY_TORCH_BUZZ = "torch_buzz";

    public static final long RESUME_DELAY_MS = 60 * 60 * 1000L; // 1 hour
    private static final long BUZZ_INTERVAL_MS = 20 * 1000L;    // 20 seconds

    /** Vibration strength level 1-5 (needs a phone with amplitude control). */
    public static final String KEY_VIB_STRENGTH = "vib_strength";
    /** Vibration length in milliseconds. */
    public static final String KEY_VIB_DURATION = "vib_duration";
    public static final int MIN_VIB_STRENGTH = 1;
    public static final int MAX_VIB_STRENGTH = 5;
    public static final int DEFAULT_VIB_STRENGTH = 3;
    public static final int MIN_VIB_DURATION = 50;
    public static final int MAX_VIB_DURATION = 1000;
    public static final int VIB_DURATION_STEP = 50;
    public static final int DEFAULT_VIB_DURATION = 150;

    public static final String PREFS = "settings";
    public static final String KEY_ENABLED = "enabled";
    public static final String KEY_SENSITIVITY = "sensitivity"; // 0 = low, 1 = medium, 2 = high
    public static final String KEY_SCREEN_OFF = "screen_off";
    public static final String KEY_BOOT = "boot";
    /** How many left/right movements are needed to toggle the flashlight. */
    public static final String KEY_MOVES = "moves";

    public static final int MIN_MOVES = 2;
    public static final int MAX_MOVES = 10;
    public static final int DEFAULT_MOVES = 4;

    /**
     * Sideways acceleration (m/s², gravity removed) a movement must reach,
     * for each sensitivity level: low, medium, high.
     */
    private static final float[] THRESHOLDS = {15f, 11f, 8f};

    /** Movements closer together than this are ignored (same swing). */
    private static final long MIN_GAP_MS = 100;
    /** If the next movement comes later than this, counting starts over. */
    private static final long MAX_GAP_MS = 700;
    /** Ignore new movements for this long after toggling. */
    private static final long COOLDOWN_MS = 1200;
    /** Low-pass filter factor used to estimate gravity on the sideways axis. */
    private static final float GRAVITY_ALPHA = 0.8f;

    private static final String CHANNEL_ID = "shake_listener";
    private static final String RESUME_CHANNEL_ID = "resume";
    private static final int NOTIFICATION_ID = 1;
    private static final int RESUME_NOTIFICATION_ID = 2;

    static volatile boolean running;

    private SensorManager sensorManager;
    private CameraManager cameraManager;
    private String torchCameraId;
    private volatile boolean torchOn;
    private PowerManager.WakeLock wakeLock;

    private float threshold = THRESHOLDS[1];
    private int movesNeeded = DEFAULT_MOVES;
    private float gravityX;
    private boolean gravityReady;
    private int lastDirection;   // -1 = left, +1 = right, 0 = none yet
    private long lastMove;
    private long lastToggle;
    private int moves;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean buzzEnabled = true;
    private int vibStrength = DEFAULT_VIB_STRENGTH;
    private int vibDuration = DEFAULT_VIB_DURATION;
    /** Keeps the CPU awake while the flashlight is on, so the 20-second buzz isn't delayed. */
    private PowerManager.WakeLock torchWakeLock;

    private final Runnable reminderBuzz = new Runnable() {
        @Override
        public void run() {
            if (!torchOn || !buzzEnabled) return;
            vibrate(ShakeService.this, vibDuration, vibStrength);
            handler.postDelayed(this, BUZZ_INTERVAL_MS);
        }
    };

    private final CameraManager.TorchCallback torchCallback = new CameraManager.TorchCallback() {
        @Override
        public void onTorchModeChanged(String cameraId, boolean enabled) {
            if (cameraId.equals(torchCameraId)) {
                torchOn = enabled;
                updateReminder();
            }
        }
    };

    // ---- Turning listening back on after the user turned it off ----

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** Call whenever the user turns listening off (app button or notification). */
    public static void turnedOffByUser(Context context) {
        SharedPreferences p = prefs(context);
        p.edit().putBoolean(KEY_ENABLED, false).apply();
        if (p.getBoolean(KEY_AUTO_RESUME, true)) {
            scheduleResume(context, System.currentTimeMillis() + RESUME_DELAY_MS);
        } else {
            cancelResume(context);
        }
    }

    public static void scheduleResume(Context context, long atMillis) {
        prefs(context).edit().putLong(KEY_RESUME_AT, atMillis).apply();
        AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        PendingIntent pi = resumePendingIntent(context);
        if (Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms()) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, pi);
        } else {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, pi);
        }
    }

    public static void cancelResume(Context context) {
        SharedPreferences p = prefs(context);
        if (p.getLong(KEY_RESUME_AT, 0) == 0) return;
        p.edit().putLong(KEY_RESUME_AT, 0).apply();
        AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        am.cancel(resumePendingIntent(context));
    }

    /** Turns listening back on now (called by the alarm, or at boot if the time has passed). */
    public static void resumeNow(Context context) {
        prefs(context).edit().putLong(KEY_RESUME_AT, 0).putBoolean(KEY_ENABLED, true).apply();
        try {
            start(context);
        } catch (RuntimeException e) {
            // Android didn't allow starting from the background: ask the user to tap instead.
            showResumeNotification(context);
        }
    }

    private static PendingIntent resumePendingIntent(Context context) {
        Intent intent = new Intent(context, BootReceiver.class).setAction(ACTION_RESUME);
        return PendingIntent.getBroadcast(context, 2, intent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    @SuppressWarnings("deprecation")
    private static void showResumeNotification(Context context) {
        NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        Notification.Builder builder;
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(
                    RESUME_CHANNEL_ID, "Turn back on", NotificationManager.IMPORTANCE_DEFAULT));
            builder = new Notification.Builder(context, RESUME_CHANNEL_ID);
        } else {
            builder = new Notification.Builder(context);
        }
        PendingIntent openApp = PendingIntent.getActivity(context, 3,
                new Intent(context, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        nm.notify(RESUME_NOTIFICATION_ID, builder
                .setSmallIcon(R.drawable.ic_stat_torch)
                .setContentTitle("Shake Torch")
                .setContentText("Tap to turn shake listening back on")
                .setContentIntent(openApp)
                .setAutoCancel(true)
                .build());
    }

    // ---- Buzz every 20 seconds while the flashlight is on ----

    private void updateReminder() {
        handler.removeCallbacks(reminderBuzz);
        if (torchOn && buzzEnabled) {
            if (torchWakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                torchWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ShakeTorch:torch");
                torchWakeLock.setReferenceCounted(false);
            }
            torchWakeLock.acquire(3 * 60 * 60 * 1000L); // safety limit: 3 hours
            handler.postDelayed(reminderBuzz, BUZZ_INTERVAL_MS);
        } else if (torchWakeLock != null && torchWakeLock.isHeld()) {
            torchWakeLock.release();
        }
    }

    public static void start(Context context) {
        Intent intent = new Intent(context, ShakeService.class);
        if (Build.VERSION.SDK_INT >= 26) {
            context.startForegroundService(intent);
        } else {
            context.startService(intent);
        }
    }

    /** Returns the id of a camera that has a flash unit (back camera preferred), or null. */
    public static String findTorchCamera(CameraManager cm) {
        String fallback = null;
        try {
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics c = cm.getCameraCharacteristics(id);
                Boolean hasFlash = c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
                if (hasFlash == null || !hasFlash) continue;
                Integer facing = c.get(CameraCharacteristics.LENS_FACING);
                if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                    return id;
                }
                if (fallback == null) fallback = id;
            }
        } catch (CameraAccessException | RuntimeException ignored) {
        }
        return fallback;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        sensorManager = (SensorManager) getSystemService(Context.SENSOR_SERVICE);
        cameraManager = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
        torchCameraId = findTorchCamera(cameraManager);
        if (torchCameraId != null) {
            cameraManager.registerTorchCallback(torchCallback, new Handler(Looper.getMainLooper()));
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        int level = prefs.getInt(KEY_SENSITIVITY, 1);
        threshold = THRESHOLDS[Math.max(0, Math.min(THRESHOLDS.length - 1, level))];
        movesNeeded = Math.max(MIN_MOVES, Math.min(MAX_MOVES, prefs.getInt(KEY_MOVES, DEFAULT_MOVES)));

        // Always enter the foreground first: Android requires it soon after startForegroundService().
        goForeground();

        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            turnedOffByUser(this);
            stopSelf();
            return START_NOT_STICKY;
        }

        // Listening is on now, so a pending "turn back on" is no longer needed.
        cancelResume(this);
        ((NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE)).cancel(RESUME_NOTIFICATION_ID);

        buzzEnabled = prefs.getBoolean(KEY_TORCH_BUZZ, true);
        vibStrength = vibStrength(prefs);
        vibDuration = vibDuration(prefs);
        updateReminder();

        moves = 0;
        lastDirection = 0;
        gravityReady = false;
        sensorManager.unregisterListener(this);
        Sensor accel = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        if (accel == null || torchCameraId == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        sensorManager.registerListener(this, accel, SensorManager.SENSOR_DELAY_GAME);

        updateWakeLock(prefs.getBoolean(KEY_SCREEN_OFF, false));
        running = true;
        return START_STICKY;
    }

    private void goForeground() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        Notification.Builder builder;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "Shake listener", NotificationManager.IMPORTANCE_LOW);
            channel.setShowBadge(false);
            nm.createNotificationChannel(channel);
            builder = new Notification.Builder(this, CHANNEL_ID);
        } else {
            builder = new Notification.Builder(this);
        }

        PendingIntent openApp = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, ShakeService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE);

        Notification notification = builder
                .setSmallIcon(R.drawable.ic_stat_torch)
                .setContentTitle("Shake Torch is on")
                .setContentText("Move the phone left-right " + movesNeeded
                        + " times to toggle the flashlight")
                .setContentIntent(openApp)
                .addAction(new Notification.Action.Builder(null, "Stop", stop).build())
                .setOngoing(true)
                .build();

        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private void updateWakeLock(boolean keepCpuAwake) {
        if (keepCpuAwake) {
            if (wakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ShakeTorch:listener");
                wakeLock.setReferenceCounted(false);
            }
            if (!wakeLock.isHeld()) wakeLock.acquire();
        } else if (wakeLock != null && wakeLock.isHeld()) {
            wakeLock.release();
        }
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        // X axis = the phone's left/right direction. Remove the slowly changing
        // gravity part so only the sideways movement is left.
        float x = event.values[0];
        if (!gravityReady) {
            gravityX = x;
            gravityReady = true;
            return;
        }
        gravityX = GRAVITY_ALPHA * gravityX + (1 - GRAVITY_ALPHA) * x;
        float sideways = x - gravityX;
        if (Math.abs(sideways) < threshold) return;

        long now = SystemClock.elapsedRealtime();
        if (now - lastToggle < COOLDOWN_MS) return;

        int direction = sideways > 0 ? 1 : -1;
        if (direction == lastDirection) {
            // Same direction as the last counted movement: part of the same swing.
            // Only keep the sequence alive if it is still recent.
            if (now - lastMove > MAX_GAP_MS) {
                moves = 1;
                lastMove = now;
            }
            return;
        }
        if (lastDirection != 0 && now - lastMove < MIN_GAP_MS) return;
        if (now - lastMove > MAX_GAP_MS) moves = 0; // too slow, start over

        lastDirection = direction;
        lastMove = now;
        moves++;
        if (moves >= movesNeeded) {
            moves = 0;
            lastDirection = 0;
            lastToggle = now;
            toggleTorch();
        }
    }

    private void toggleTorch() {
        try {
            cameraManager.setTorchMode(torchCameraId, !torchOn);
            vibrate(this, vibDuration, vibStrength);
        } catch (CameraAccessException | IllegalArgumentException e) {
            // Camera is busy (e.g. the camera app is open) – nothing we can do.
        }
    }

    public static int vibStrength(SharedPreferences p) {
        return Math.max(MIN_VIB_STRENGTH, Math.min(MAX_VIB_STRENGTH,
                p.getInt(KEY_VIB_STRENGTH, DEFAULT_VIB_STRENGTH)));
    }

    public static int vibDuration(SharedPreferences p) {
        return Math.max(MIN_VIB_DURATION, Math.min(MAX_VIB_DURATION,
                p.getInt(KEY_VIB_DURATION, DEFAULT_VIB_DURATION)));
    }

    /** True if the phone can change vibration strength (Android 8+ and supported hardware). */
    public static boolean canSetStrength(Context context) {
        Vibrator v = (Vibrator) context.getSystemService(Context.VIBRATOR_SERVICE);
        return v != null && Build.VERSION.SDK_INT >= 26 && v.hasAmplitudeControl();
    }

    /** Vibrates for durationMs at strength 1-5. */
    @SuppressWarnings("deprecation")
    public static void vibrate(Context context, long durationMs, int strength) {
        Vibrator v = (Vibrator) context.getSystemService(Context.VIBRATOR_SERVICE);
        if (v == null || !v.hasVibrator()) return;
        if (Build.VERSION.SDK_INT >= 26) {
            int amplitude = v.hasAmplitudeControl()
                    ? Math.round(255f * strength / MAX_VIB_STRENGTH)
                    : VibrationEffect.DEFAULT_AMPLITUDE;
            v.vibrate(VibrationEffect.createOneShot(durationMs, amplitude));
        } else {
            v.vibrate(durationMs);
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
    }

    @Override
    public void onDestroy() {
        running = false;
        handler.removeCallbacks(reminderBuzz);
        if (torchWakeLock != null && torchWakeLock.isHeld()) torchWakeLock.release();
        sensorManager.unregisterListener(this);
        if (torchCameraId != null) {
            cameraManager.unregisterTorchCallback(torchCallback);
        }
        updateWakeLock(false);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
