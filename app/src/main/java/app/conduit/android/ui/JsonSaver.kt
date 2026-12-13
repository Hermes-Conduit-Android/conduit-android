package app.conduit.android.ui

import androidx.compose.runtime.saveable.Saver
import kotlinx.serialization.json.Json

private val saveableJson = Json { ignoreUnknownKeys = true }

internal inline fun <reified T> jsonSaver(): Saver<T, String> = Saver(
    save = { value -> if (value == null) null else saveableJson.encodeToString(value) },
    restore = { raw -> runCatching { saveableJson.decodeFromString<T>(raw) }.getOrNull() },
)
