package com.textrelay.relay;

import android.app.PendingIntent;
import android.content.Intent;
import android.os.Build;
import android.telephony.SmsManager;

/**
 * Whether a text handed to Android as an SMS or MMS went as one. From Android 17 on it's offered to the phone's own
 * messaging app first, which may take it over and send it as RCS (android.service.messaging's
 * AlternativeMessageTransportService). The sender isn't told so outright, but the word that it went shows it: Android's
 * own says how the text was sent, and the one for a text the messaging app took over says nothing.
 */
final class Upgrade {
    private static final int SINCE = 37;
    /** This phone's Android; tests set another. */
    static int sdk = Build.VERSION.SDK_INT;

    private Upgrade() {
    }

    /** For the word that a text went: one Android may write on, where there's something to read from it. */
    static int flags() {
        return PendingIntent.FLAG_ONE_SHOT | (sdk >= SINCE ? PendingIntent.FLAG_MUTABLE : PendingIntent.FLAG_IMMUTABLE);
    }

    /** The word that a text (SMS) went: did it go as RCS? */
    static boolean text(Intent word) {
        return sdk >= SINCE && !word.hasExtra("format");
    }

    /** The same for a picture or a file (MMS). */
    static boolean file(Intent word) {
        return sdk >= SINCE && !word.hasExtra(SmsManager.EXTRA_MMS_HTTP_STATUS) && !word.hasExtra("android.telephony.extra.HANDLED_BY_CARRIER_APP")
                && !word.hasExtra("android.telephony.extra.LAST_CONNECTION_FAILURE_CAUSE_CODE");
    }
}
