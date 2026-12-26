package app.conduit.android.ui

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.conduit.android.data.AppLanguages
import app.conduit.android.data.AppStrings
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * The in-app App Language (iOS `AppLanguageStore`, AppLanguage.swift): a
 * Conduit-only UI language, "System Default" or one of the shipped languages.
 *
 * It is kept in its own preferences file, read before anything draws. Every
 * Activity wraps its base context with [wrap], so Android's own resources,
 * date formats and `Locale.getDefault()` follow the pick; [tr] looks the
 * English text up in the generated `l_*` string resources of the same
 * language. A pick recreates the Activity, which redraws every screen.
 */
object AppLanguageController {
    private const val PREFS = "conduit.language"
    private const val KEY = "conduit.appLanguage"

    private lateinit var appContext: Context
    private var systemLocale: Locale = Locale.getDefault()

    /** What Settings shows as picked: "system" or a shipped tag. Read by Compose. */
    var selection: String by mutableStateOf(AppLanguages.SYSTEM)
        private set

    @Volatile
    private var resources: Resources? = null
    private val ids = ConcurrentHashMap<String, Int>()

    /** Call once from `Application.attachBaseContext`/`onCreate`, before any screen. */
    fun init(context: Context) {
        appContext = context.applicationContext ?: context
        systemLocale = Resources.getSystem().configuration.locales[0]
        val stored = AppLanguages.parse(
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null),
        )
        apply(stored)
        AppStrings.resolver = ::lookup
        AppStrings.pluralResolver = ::lookupPlural
        // The language's own plural rules (Russian one/few/many, Chinese only other…).
        AppStrings.pluralCategory = { n ->
            android.icu.text.PluralRules.forLocale(Locale.getDefault()).select(n.toDouble())
        }
    }

    /** The context an Activity should use: the app language's configuration when one is pinned. */
    fun wrap(base: Context): Context {
        val stored = AppLanguages.parse(base.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null))
        if (stored == AppLanguages.SYSTEM) return base
        val locale = AppLanguages.localeOf(stored)
        // Only the language: a full copy would keep an Activity that handles its own changes as it was
        // before a rotation, a fold or dark mode.
        val configuration = Configuration().apply { fontScale = 0f }
        configuration.setLocale(locale)
        configuration.setLayoutDirection(locale)
        return base.createConfigurationContext(configuration)
    }

    /** Picks [tag] ("system" or a shipped tag), saves it and redraws [activity] in it. */
    fun select(activity: Activity, tag: String) {
        val chosen = AppLanguages.parse(tag)
        if (chosen == selection) return
        activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, chosen).apply()
        apply(chosen)
        activity.recreate()
    }

    private fun apply(tag: String) {
        selection = tag
        AppLanguages.selection = tag
        val locale = if (tag == AppLanguages.SYSTEM) systemLocale else AppLanguages.localeOf(tag)
        Locale.setDefault(locale)
        resources = if (tag == AppLanguages.SYSTEM) {
            appContext.resources
        } else {
            val configuration = Configuration(appContext.resources.configuration)
            configuration.setLocale(locale)
            appContext.createConfigurationContext(configuration).resources
        }
    }

    private fun lookupPlural(english: String, category: String): String? = lookup(english, "_$category")

    private fun lookup(english: String, suffix: String = ""): String? {
        val res = resources ?: return null
        val id = ids.getOrPut(english + suffix) {
            res.getIdentifier(AppStrings.resourceName(english) + suffix, "string", appContext.packageName)
        }
        return if (id == 0) null else runCatching { res.getString(id) }.getOrNull()
    }
}
