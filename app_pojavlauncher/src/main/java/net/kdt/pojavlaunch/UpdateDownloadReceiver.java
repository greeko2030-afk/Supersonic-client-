package net.kdt.pojavlaunch;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * NOT USED ANYMORE.
 *
 * The updater now watches the download itself (see AppUpdater), because a receiver declared in
 * AndroidManifest.xml crashes with "LocaleUtils cannot be cast to ContextImpl".
 *
 * This class is not declared in AndroidManifest.xml and does nothing. It only exists so that
 * old copies of the project still compile. You can safely delete this file.
 */
public class UpdateDownloadReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        // Intentionally empty.
    }
}
