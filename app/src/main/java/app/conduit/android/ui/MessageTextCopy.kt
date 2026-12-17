package app.conduit.android.ui

/** A message as plain text: markdown marks are formatting, not content. */
internal fun roomCopyText(markdown: String): String =
    app.conduit.android.voice.SpokenText.copyMarkdown(markdown)

internal fun copyRoomMessage(context: android.content.Context, markdown: String) {
    val clipboard = context.getSystemService(android.content.ClipboardManager::class.java)
    clipboard?.setPrimaryClip(
        android.content.ClipData.newPlainText("Message", roomCopyText(markdown)),
    )
}
