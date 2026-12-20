package redxax.oxy.remotely.android;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public final class AndroidInstallResult extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        ((RemotelyApplication) context.getApplicationContext()).updates().result(intent);
    }
}
