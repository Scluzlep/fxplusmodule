package androidx.browser.customtabs;

import android.content.Context;

public class CustomTabsClient {
    public CustomTabsClient() {
    }

    public static boolean bindCustomTabsService(
            Context context,
            String packageName,
            CustomTabsServiceConnection connection
    ) {
        return false;
    }

    public CustomTabsSession newSession(CustomTabsCallback callback) {
        return null;
    }
}
