package app.conduit.android.launch

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.AlarmManager
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.view.accessibility.AccessibilityManager
import androidx.core.app.NotificationManagerCompat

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

    /** Whether Conduit may change Do Not Disturb (granted in Settings, not by a runtime prompt). */
    fun dndAllowed(context: Context): Boolean =
        context.getSystemService(NotificationManager::class.java)?.isNotificationPolicyAccessGranted == true

    /** Whether the user turned on Conduit's accessibility service in Settings > Accessibility. */
    @Volatile
    var accessibility: (Context) -> Boolean = { context ->
        context.getSystemService(AccessibilityManager::class.java)
            ?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            ?.any { info ->
                val service = info.resolveInfo?.serviceInfo
                service != null && service.packageName == context.packageName &&
                    service.name == MiniAppAccessibilityService::class.java.name
            } == true
    }

    /** Whether Android has been told Conduit may read other apps' notifications. */
    fun listenerEnabled(context: Context): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            manager.isNotificationListenerAccessGranted(ComponentName(context, MiniAppNotificationListener::class.java))
        } else {
            NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)
        }
    }

    /** The interruption filter as the page names it. */
    fun dndMode(filter: Int): String = when (filter) {
        NotificationManager.INTERRUPTION_FILTER_ALL -> "all"
        NotificationManager.INTERRUPTION_FILTER_PRIORITY -> "priority"
        NotificationManager.INTERRUPTION_FILTER_NONE -> "none"
        NotificationManager.INTERRUPTION_FILTER_ALARMS -> "alarms"
        else -> "unknown"
    }
}
