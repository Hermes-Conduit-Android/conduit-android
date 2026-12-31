package app.conduit.android.launch

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import app.conduit.android.data.MiniAppLimits
import app.conduit.android.data.tr
import org.json.JSONArray
import org.json.JSONObject

/**
 * The other apps on the phone: which are installed (the manifest declares
 * `QUERY_ALL_PACKAGES` for it), and asking Android to uninstall one
 * (`REQUEST_DELETE_PACKAGES`). Android shows its own uninstall question
 * every time, and the user can say no there.
 */
internal class MiniAppApps(private val activity: Activity) {
    /** Installed apps, those with an icon to open first and then by name: `label`, `package`, `launchable`. */
    fun list(): JSONArray {
        val manager = activity.packageManager
        val launchable = launchablePackages(manager)
        val apps = manager.getInstalledApplications(0)
            .map { info ->
                val label = runCatching { manager.getApplicationLabel(info).toString() }.getOrDefault("").ifEmpty { info.packageName }
                Triple(label, info.packageName, info.packageName in launchable)
            }
            .sortedWith(compareByDescending<Triple<String, String, Boolean>> { it.third }.thenBy { it.first.lowercase() }.thenBy { it.second })
            .take(MiniAppLimits.MAX_APPS)
        return JSONArray().apply {
            for ((label, packageName, canOpen) in apps) {
                put(JSONObject().put("label", label).put("package", packageName).put("launchable", canOpen))
            }
        }
    }

    /** The package to uninstall and the intent that asks Android about it. Refuses Conduit itself and apps that aren't installed. */
    fun uninstall(options: JSONObject): Pair<String, Intent> {
        val name = options.optString("package").trim()
        if (name.length > MAX_PACKAGE_NAME || !PACKAGE_NAME.matches(name)) throw MiniAppRefusal(tr("Name an app to uninstall"))
        if (name == activity.packageName) throw MiniAppRefusal(tr("An app can't uninstall Conduit"))
        if (!installed(activity, name)) throw MiniAppRefusal(tr("That app isn't installed"))
        return name to Intent(Intent.ACTION_DELETE, Uri.parse("package:$name"))
    }

    private fun launchablePackages(manager: PackageManager): Set<String> =
        manager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .map { it.activityInfo.packageName }.toSet()

    companion object {
        private const val MAX_PACKAGE_NAME = 255
        private val PACKAGE_NAME = Regex("""[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z0-9_]+)+""")

        /** Whether [packageName] is installed on the phone now. */
        fun installed(context: Context, packageName: String): Boolean = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(packageName, 0)
            }
        }.isSuccess
    }
}
