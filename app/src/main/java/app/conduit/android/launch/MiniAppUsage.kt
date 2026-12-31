package app.conduit.android.launch

import android.app.usage.UsageStatsManager
import android.content.Context
import app.conduit.android.data.MiniAppLimits
import app.conduit.android.data.tr
import org.json.JSONArray
import org.json.JSONObject

/**
 * How much other apps were used, from Android's `UsageStatsManager`. Reading
 * it needs the Usage access switch in Android's settings (`PACKAGE_USAGE_STATS`).
 */
internal class MiniAppUsage(private val context: Context) {
    /** Apps used in the last [options] `hours` (1 to 24, the default 24), most used first: `app`, `package`, `ms`, `lastUsed`. */
    fun read(options: JSONObject): JSONArray {
        val manager = context.getSystemService(UsageStatsManager::class.java)
            ?: throw MiniAppRefusal(tr("This phone can't say how apps are used"))
        val hours = options.optInt("hours", 24)
        if (hours < 1 || hours > 24) throw MiniAppRefusal(tr("Ask for 1 to 24 hours"))
        val end = System.currentTimeMillis()
        val stats = runCatching { manager.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, end - hours * HOUR_MS, end) }.getOrNull()
            ?: throw MiniAppRefusal(tr("Allow Conduit to see how apps are used in Settings, then try again."))
        val manager2 = context.packageManager
        val used = stats
            .filter { it.packageName != context.packageName && it.totalTimeInForeground > 0 }
            .groupBy { it.packageName }
            .map { (name, list) -> Triple(name, list.sumOf { it.totalTimeInForeground }, list.maxOf { it.lastTimeUsed }) }
            .sortedByDescending { it.second }
            .take(MiniAppLimits.MAX_USAGE_APPS)
        return JSONArray().apply {
            for ((name, ms, lastUsed) in used) {
                // Android 11 may hide other apps' names without the app-list permission: the package name is always there.
                val label = runCatching { manager2.getApplicationLabel(manager2.getApplicationInfo(name, 0)).toString() }
                    .getOrNull().orEmpty().ifEmpty { name }
                put(JSONObject().put("app", label).put("package", name).put("ms", ms).put("lastUsed", lastUsed))
            }
        }
    }

    private companion object {
        const val HOUR_MS = 60 * 60 * 1000L
    }
}
