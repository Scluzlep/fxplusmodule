package androidx.browser.customtabs;

import android.net.Uri;
import android.os.Bundle;
import java.util.List;

public class CustomTabsSession {
    public CustomTabsSession() {
    }

    public boolean mayLaunchUrl(Uri url, Bundle extras, List<Bundle> otherLikelyBundles) {
        return false;
    }
}
