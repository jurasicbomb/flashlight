package app.shaketorch;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

/** Restarts the shake listener after a reboot, if the user asked for that. */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (!Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) return;
        SharedPreferences prefs = context.getSharedPreferences(ShakeService.PREFS, Context.MODE_PRIVATE);
        if (prefs.getBoolean(ShakeService.KEY_BOOT, false)
                && prefs.getBoolean(ShakeService.KEY_ENABLED, false)) {
            ShakeService.start(context);
        }
    }
}
