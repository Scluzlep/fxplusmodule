package androidx.browser.customtabs;

import android.content.Intent;
import android.os.Bundle;

public final class CustomTabsIntent {
    private static final String EXTRA_SESSION = "android.support.customtabs.extra.SESSION";

    public final Intent intent;
    public final Bundle startAnimationBundle;

    CustomTabsIntent(Intent intent, Bundle startAnimationBundle) {
        this.intent = intent;
        this.startAnimationBundle = startAnimationBundle;
    }

    public static final class Builder {
        private final Intent mIntent = new Intent(Intent.ACTION_VIEW);

        public Builder() {
            this(null);
        }

        public Builder(CustomTabsSession session) {
            Bundle bundle = new Bundle();
            bundle.putBinder(EXTRA_SESSION, null);
            mIntent.putExtras(bundle);
        }

        public CustomTabsIntent build() {
            return new CustomTabsIntent(mIntent, null);
        }
    }
}
