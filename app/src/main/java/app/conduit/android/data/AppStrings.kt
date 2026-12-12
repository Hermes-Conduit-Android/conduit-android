package app.conduit.android.data

import java.security.MessageDigest
import java.util.Locale

/**
 * The app's words in the chosen language. Like iOS, the English text is the
 * key: [tr] returns the translation of an English string the iOS String
 * Catalogs also hold, and the English text itself when there is none (a
 * server's own words, a name, an untranslated string).
 *
 * The translations are Android string resources generated from the iOS
 * catalogs by `tools/l10n/gen_strings.py` (`l10n_strings.xml` in each values folder); the
 * resource of an English string is named by [resourceName]. Pure Kotlin: the
 * Android side plugs in [resolver] (see `ui/AppLanguageController`), so JVM
 * tests see plain English.
 */
object AppStrings {
    /** English text → its translation, or null; set at launch by the Android side. */
    @Volatile
    var resolver: ((String) -> String?)? = null

    /** Name of the string resource that holds [english]'s translations. */
    fun resourceName(english: String): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(english.toByteArray(Charsets.UTF_8))
        return "l_" + digest.joinToString("") { "%02x".format(it) }.take(12)
    }

    fun translate(english: String, fallback: String = english): String =
        resolver?.invoke(english) ?: fallback

    /**
     * English pattern + plural category ("one", "few", "other"…) → that form of
     * the sentence, or null; the iOS catalogs' plural variations. Set by the
     * Android side next to [resolver].
     */
    @Volatile
    var pluralResolver: ((String, String) -> String?)? = null

    /** Plural category of a count in the app language; English rules until the Android side plugs ICU in. */
    @Volatile
    var pluralCategory: (Long) -> String = { if (it == 1L) "one" else "other" }

    /** The plural form of [pattern] for [count] (a [Number], else "other"), or null when the catalogs have none. */
    fun translatePlural(pattern: String, count: Any?): String? {
        val resolve = pluralResolver ?: return null
        val category = (count as? Number)?.let { pluralCategory(it.toLong()) } ?: "other"
        return resolve(pattern, category) ?: if (category != "other") resolve(pattern, "other") else null
    }
}

/** [english], in the app language when the iOS catalogs translate it. */
fun tr(english: String): String = AppStrings.translate(english)

/**
 * [key] translated in the app language when the iOS catalogs hold it, else [fallback].
 * Use when an iOS disambiguation key (e.g. `"Work (workstreams)"`) differs from its English display text (`"Work"`).
 */
fun tr(key: String, fallback: String): String = AppStrings.translate(key, fallback)

/**
 * A sentence with blanks: [pattern] is the English text with `%s` where each
 * of [args] goes (iOS `%@` / `%lld`), translated, then filled in.
 */
fun trf(pattern: String, vararg args: Any?): String =
    runCatching {
        String.format(
            Locale.getDefault(),
            AppStrings.translatePlural(pattern, args.firstOrNull()) ?: AppStrings.translate(pattern),
            *args,
        )
    }
        .getOrElse { String.format(Locale.ROOT, pattern, *args) }
