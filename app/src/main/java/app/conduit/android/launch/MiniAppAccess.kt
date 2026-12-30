package app.conduit.android.launch

import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Context
import android.os.Build

/**
 * The Android switches no runtime permission covers. They are functions here
 * so the rules around them can be checked without a phone.
 */
object MiniAppAccess {
    /** Whether Conduit may set exact alarms (Android 12+ asks in Settings). */
    @Volatile
    var exactAlarms: (Context) -> Boolean = { context ->
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            context.getSystemService(AlarmManager::class.java)?.canScheduleExactAlarms() == true
    }

    /** Whether Conduit may take over the screen with a notification (Android 14+ asks in Settings). */
    @Volatile
    var fullScreen: (Context) -> Boolean = { context ->
        Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE ||
            context.getSystemService(NotificationManager::class.java)?.canUseFullScreenIntent() == true
    }
}
