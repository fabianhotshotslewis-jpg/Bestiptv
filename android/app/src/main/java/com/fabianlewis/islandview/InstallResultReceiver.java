package com.fabianlewis.islandview;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;

/** Android reports back here: shows the "Update this app?" screen, then the result. */
public class InstallResultReceiver extends BroadcastReceiver {
    static AppUpdaterPlugin plugin;

    @Override
    public void onReceive(Context c, Intent i) {
        int status = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = i.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirm != null) {
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                c.startActivity(confirm);
            }
            if (plugin != null) plugin.report(status, "waiting");
            return;
        }
        if (plugin != null) plugin.report(status, i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE));
    }
}
