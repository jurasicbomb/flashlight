package app.shaketorch;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

/**
 * Handles two events:
 * - the alarm that turns listening back on 1 hour after the user turned it off;
 * - phone restart: starts listening again if the user asked for that, and
 *   re-creates a pending "turn back on" alarm (alarms are lost on reboot).
 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        SharedPreferences prefs = context.getSharedPreferences(ShakeService.PREFS, Context.MODE_PRIVATE);

        if (ShakeService.ACTION_RESUME.equals(action)) {
            if (!ShakeService.running) ShakeService.resumeNow(context);
            return;
        }

        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)) return;

        long resumeAt = prefs.getLong(ShakeService.KEY_RESUME_AT, 0);
        if (resumeAt > 0) {
            if (resumeAt <= System.currentTimeMillis()) {
                ShakeService.resumeNow(context);
            } else {
                ShakeService.scheduleResume(context, resumeAt);
            }
            return;
        }

        if (prefs.getBoolean(ShakeService.KEY_BOOT, false)
                && prefs.getBoolean(ShakeService.KEY_ENABLED, false)) {
            ShakeService.start(context);
        }
    }
}
