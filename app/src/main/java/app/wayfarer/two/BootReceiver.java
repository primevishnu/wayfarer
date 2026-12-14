package app.wayfarer.two;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Resumes sharing after the phone restarts or the app is updated, but only when the person
 * switched on "Resume after restart" and sharing was on beforehand. Android allows this only
 * with the "Allow all the time" location permission.
 */
public final class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        String action = intent == null ? null : intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action) && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) return;
        if (!Vault.enabled(context) || !Vault.alwaysOn(context) || Vault.gone(context) || !SharingService.hasBackgroundPermission(context)) return;
        try { SharingService.start(context); } catch (RuntimeException refused) { /* shown as "interrupted" when the app is next opened */ }
    }
}
