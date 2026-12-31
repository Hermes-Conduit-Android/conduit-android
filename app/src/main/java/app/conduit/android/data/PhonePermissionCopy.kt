package app.conduit.android.data

/**
 * Plain words for a phone ability that is off for want of permission: which
 * permission is off and where to turn it on. No Android permission constant,
 * API wording or technical jargon belongs in anything shown to the user;
 * Android-only strings that iOS has no text to match stay in English.
 */
internal object PhonePermissionCopy {
    fun dictation(): String = tr("Dictation needs microphone access. You can allow it in Settings > Permissions.")

    fun voice(): String = tr("Voice needs microphone access. You can allow it in Settings > Permissions.")

    fun wakePhrase(): String = tr("A wake phrase needs microphone access. You can allow it in Settings > Permissions.")

    fun camera(): String = tr("Taking a photo or video needs camera access. You can allow it in Settings > Permissions.")

    fun scanner(): String = tr("Scanning a code needs camera access. You can allow it in Settings > Permissions.")

    fun notifications(): String = tr("Notifications aren't allowed yet. You can allow them in Settings > Permissions.")

    fun contacts(): String = tr("Conduit doesn't have access to your contacts. Allow it in Settings > Permissions.")

    fun calendar(): String = tr("Conduit doesn't have access to your calendar. Allow it in Settings > Permissions.")

    fun location(): String = tr("Conduit isn't allowed to use location. Allow it in Settings > Permissions.")

    fun screenCapture(): String = tr("Screen capture needs your permission. Tap Start now in the prompt to let Conduit see the screen.")

    fun health(): String = tr("Health Connect hasn't allowed every health group yet. Allow them in Settings > Health.")
}
