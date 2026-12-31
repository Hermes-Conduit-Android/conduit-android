package app.conduit.android.launch

import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.LocaleList
import android.os.PowerManager
import android.os.StatFs
import org.json.JSONArray
import org.json.JSONObject

/**
 * What the phone is, without any permission: its model and Android version,
 * language, storage space and how warm it is.
 */
internal object MiniAppPhone {
    fun details(context: Context): JSONObject {
        val languages = LocaleList.getDefault()
        val tags = JSONArray().apply { for (i in 0 until languages.size()) put(languages.get(i).toLanguageTag()) }
        val stat = StatFs(Environment.getDataDirectory().path)
        return JSONObject()
            .put("manufacturer", Build.MANUFACTURER)
            .put("model", Build.MODEL)
            .put("android", Build.VERSION.RELEASE.orEmpty())
            .put("sdk", Build.VERSION.SDK_INT)
            .put("language", tags.optString(0))
            .put("languages", tags)
            .put("storage", JSONObject().put("total", stat.totalBytes).put("free", stat.availableBytes))
            .put("thermal", thermal(context))
    }

    /** How warm the phone is, as PowerManager's thermal status names it; null before Android 10. */
    private fun thermal(context: Context): Any {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return JSONObject.NULL
        val manager = context.getSystemService(PowerManager::class.java) ?: return JSONObject.NULL
        return when (manager.currentThermalStatus) {
            PowerManager.THERMAL_STATUS_NONE -> "none"
            PowerManager.THERMAL_STATUS_LIGHT -> "light"
            PowerManager.THERMAL_STATUS_MODERATE -> "moderate"
            PowerManager.THERMAL_STATUS_SEVERE -> "severe"
            PowerManager.THERMAL_STATUS_CRITICAL -> "critical"
            PowerManager.THERMAL_STATUS_EMERGENCY -> "emergency"
            PowerManager.THERMAL_STATUS_SHUTDOWN -> "shutdown"
            else -> JSONObject.NULL
        }
    }
}
