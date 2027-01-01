package app.conduit.android.launch

import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import app.conduit.android.data.tr

/**
 * Lets a mini app the user allowed lock the screen, as an active device
 * admin. The user turns Conduit on in Settings > Device admin apps first
 * ([activate] opens Android's own screen for it), and the policy it asks for
 * is only `force-lock`: nothing else a device admin could do.
 */
class MiniAppDeviceAdmin : DeviceAdminReceiver()

/** The device admin switch and the screen lock behind [MiniAppDeviceAdmin]. */
internal object MiniAppLock {
    private fun admin(context: Context) = ComponentName(context, MiniAppDeviceAdmin::class.java)

    /** Whether the user turned Conduit on as a device admin. */
    fun active(context: Context): Boolean =
        context.getSystemService(DevicePolicyManager::class.java)?.isAdminActive(admin(context)) == true

    /** Locks the screen now; false when Conduit isn't an admin or Android refused. */
    fun lock(context: Context): Boolean {
        val manager = context.getSystemService(DevicePolicyManager::class.java) ?: return false
        if (!manager.isAdminActive(admin(context))) return false
        return runCatching { manager.lockNow() }.isSuccess
    }

    /** Android's own screen for turning Conduit on as a device admin. */
    fun activate(context: Context): Intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
        .putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, admin(context))
        .putExtra(
            DevicePolicyManager.EXTRA_ADD_EXPLANATION,
            tr("A mini app you allow can lock the screen. Conduit asks for nothing else as a device admin."),
        )
}
