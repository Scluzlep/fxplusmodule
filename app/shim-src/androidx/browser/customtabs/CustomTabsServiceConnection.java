package androidx.browser.customtabs;

import android.content.ComponentName;
import android.content.ServiceConnection;
import android.os.IBinder;

public class CustomTabsServiceConnection implements ServiceConnection {
    public CustomTabsServiceConnection() {
    }

    @Override
    public void onServiceConnected(ComponentName name, IBinder service) {
    }

    @Override
    public void onServiceDisconnected(ComponentName name) {
    }

    public void onCustomTabsServiceConnected(ComponentName name, CustomTabsClient client) {
    }
}
