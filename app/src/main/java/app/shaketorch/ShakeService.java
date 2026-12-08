package app.shaketorch;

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
 * flashlight when the phone is shaken (two strong jolts in quick succession).
 */
public class ShakeService extends Service implements SensorEventListener {

    public static final String ACTION_STOP = "app.shaketorch.action.STOP";

    public static final String PREFS = "settings";
    public static final String KEY_ENABLED = "enabled";
    public static final String KEY_SENSITIVITY = "sensitivity"; // 0 = low, 1 = medium, 2 = high
    public static final String KEY_SCREEN_OFF = "screen_off";
    public static final String KEY_BOOT = "boot";

    /** Shake strength (in g) needed for each sensitivity level. */
    private static final float[] THRESHOLDS = {3.0f, 2.5f, 2.0f};

    /** Jolts closer together than this count as one jolt. */
    private static final long MIN_GAP_MS = 150;
    /** Two jolts must happen within this window to count as a shake. */
    private static final long SHAKE_WINDOW_MS = 800;
    /** Ignore new shakes for this long after toggling. */
    private static final long COOLDOWN_MS = 1200;

    private static final String CHANNEL_ID = "shake_listener";
    private static final int NOTIFICATION_ID = 1;

    static volatile boolean running;

    private SensorManager sensorManager;
    private CameraManager cameraManager;
    private String torchCameraId;
    private volatile boolean torchOn;
    private PowerManager.WakeLock wakeLock;

    private float threshold = THRESHOLDS[1];
    private long lastJolt;
    private long lastToggle;
    private int jolts;

    private final CameraManager.TorchCallback torchCallback = new CameraManager.TorchCallback() {
        @Override
        public void onTorchModeChanged(String cameraId, boolean enabled) {
            if (cameraId.equals(torchCameraId)) {
                torchOn = enabled;
            }
        }
    };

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
        // Always enter the foreground first: Android requires it soon after startForegroundService().
        goForeground();

        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, false).apply();
            stopSelf();
            return START_NOT_STICKY;
        }

        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        int level = prefs.getInt(KEY_SENSITIVITY, 1);
        threshold = THRESHOLDS[Math.max(0, Math.min(THRESHOLDS.length - 1, level))];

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
                .setContentText("Shake the phone twice to toggle the flashlight")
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
        float x = event.values[0];
        float y = event.values[1];
        float z = event.values[2];
        double g = Math.sqrt(x * x + y * y + z * z) / SensorManager.GRAVITY_EARTH;
        if (g < threshold) return;

        long now = SystemClock.elapsedRealtime();
        if (now - lastToggle < COOLDOWN_MS) return;
        if (now - lastJolt < MIN_GAP_MS) return;      // still the same jolt
        if (now - lastJolt > SHAKE_WINDOW_MS) jolts = 0; // too slow, start over

        lastJolt = now;
        jolts++;
        if (jolts >= 2) {
            jolts = 0;
            lastToggle = now;
            toggleTorch();
        }
    }

    private void toggleTorch() {
        try {
            cameraManager.setTorchMode(torchCameraId, !torchOn);
            vibrate();
        } catch (CameraAccessException | IllegalArgumentException e) {
            // Camera is busy (e.g. the camera app is open) – nothing we can do.
        }
    }

    @SuppressWarnings("deprecation")
    private void vibrate() {
        Vibrator v = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
        if (v == null || !v.hasVibrator()) return;
        if (Build.VERSION.SDK_INT >= 26) {
            v.vibrate(VibrationEffect.createOneShot(40, VibrationEffect.DEFAULT_AMPLITUDE));
        } else {
            v.vibrate(40);
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
    }

    @Override
    public void onDestroy() {
        running = false;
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
