package app.conduit.android.launch

import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.conduit.android.ConduitApp
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.ui.AppLanguageController
import app.conduit.android.ui.ConduitTheme
import app.conduit.android.ui.Footnote
import app.conduit.android.ui.theme.AccentButtonStyle
import app.conduit.android.ui.theme.ConduitAccentButton
import app.conduit.android.ui.theme.ConduitSectionHeader
import app.conduit.android.ui.theme.ConduitSettingsCard
import app.conduit.android.ui.theme.SettingsSegmentedBar
import app.conduit.android.ui.theme.SettingsSubpageScaffold
import app.conduit.android.ui.theme.SettingsToggleRow
import kotlin.math.roundToInt

/**
 * Settings for one placed launcher widget, shown when it is added and, where
 * the launcher supports it, when it is reconfigured. The result stays
 * CANCELED until Save, so backing out removes a widget that was just added.
 */
open class LauncherWidgetConfigActivity : ComponentActivity() {
    protected open val dock = false
    private val provider get() = if (dock) AgentDockWidget::class.java else LauncherWidget::class.java
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLanguageController.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        setResult(RESULT_CANCELED, resultIntent(id))
        // The intent is untrusted: only a live widget of this provider may be configured.
        if (!WidgetSettingsStore.owns(this, id, provider)) {
            finish()
            return
        }
        val state = if (dock) (application as? ConduitApp)?.agentDock else null
        val (saved, initial) = if (dock) WidgetSettingsStore.loadDock(this, id)
        else WidgetSettingsStore.load(this, id) to null
        // A widget being added starts with the JARVIS look. One saved before themes keeps its Material You look.
        val start = if (WidgetSettingsStore.isSaved(this, id, dock)) saved else saved.forTheme(WidgetTheme.JARVIS)
        setContent {
            ConduitTheme {
                var look by rememberSaveable(stateSaver = LookSaver) { mutableStateOf(start) }
                var previewSize by rememberSaveable { mutableStateOf(PreviewSize.STANDARD) }
                val revision = state?.revision?.collectAsState()?.value
                val scope = remember(revision) { state?.scope() }
                val bots = remember(revision) { state?.bots() }
                val debuggable = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
                var launcherPrivate by rememberSaveable { mutableStateOf(saved.showPrivateContent) }
                var dockPrivate by remember(scope) {
                    mutableStateOf(saved.showPrivateContent && initial?.scope == scope && scope != null)
                }
                val showPrivate = if (dock) dockPrivate else launcherPrivate
                var selected by remember(scope) {
                    mutableStateOf(initial?.takeIf { it.scope == scope }?.bots.orEmpty())
                }
                val settings = look.copy(showPrivateContent = showPrivate)
                var problem by remember { mutableStateOf<String?>(null) }
                // The preview shows the chosen agents, or samples that name nobody while none is chosen.
                val tiles = remember(showPrivate, selected, bots) {
                    val chosen = selected.mapIndexedNotNull { slot, target -> bots?.singleOrNull(target::matches)?.let { slot to it } }
                    if (chosen.isEmpty()) sampleTiles(3) else dockTiles(showPrivate, chosen) { state?.picture(it) }
                }
                SettingsSubpageScaffold(title = if (dock) tr("Agent Dock") else tr("Widget settings"), onBack = ::finish) {
                    item(key = "preview") { PreviewSection(dock, settings, previewSize, { previewSize = it }, tiles) }
                    if (dock) item(key = "agents") {
                        ConduitSectionHeader(title = tr("Bots"), horizontalPadding = 0.dp)
                        ConduitSettingsCard(modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(14.dp)) {
                                if (debuggable) Footnote("Debug: ${state?.diagnose()}")
                                if (scope == null) Footnote(tr("Conduit is signed out, locked or reconnecting. Open Conduit, sign in or unlock it, then come back here."))
                                else if (bots.isNullOrEmpty()) Footnote(tr("Open Bots in Conduit to load your agents."))
                                selected.forEachIndexed { index, target ->
                                    val label = bots?.singleOrNull(target::matches)?.displayLabel ?: tr("Unavailable agent")
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(label, Modifier.weight(1f))
                                        if (index > 0) TextButton(onClick = {
                                            selected = selected.toMutableList().apply { add(index - 1, removeAt(index)) }
                                        }) { Text(trf("Move %s up", label)) }
                                        TextButton(onClick = { selected = selected - target }) { Text(tr("Remove")) }
                                    }
                                }
                                if (selected.size < DOCK_LIMIT) {
                                    bots.orEmpty().filter { selected.none { target -> target.id == it.name } }.forEach { bot ->
                                        TextButton(onClick = { selected = selected + DockBot(bot.name, bot.canonicalSessionId) }) {
                                            Text(trf("Add %s", bot.displayLabel))
                                        }
                                    }
                                }
                            }
                        }
                    }
                    item(key = "appearance") { AppearanceSection(dock, look) { look = it } }
                    item(key = "privacy") {
                        ConduitSectionHeader(title = tr("Privacy"), horizontalPadding = 0.dp)
                        ConduitSettingsCard(modifier = Modifier.fillMaxWidth()) {
                            SettingsToggleRow(
                                title = tr("Show private content"),
                                subtitle = if (dock) tr("Show agent names and pictures on your home screen, where anyone who can see or unlock your phone can read them. Opening a chat still follows your app lock.")
                                else tr("Off keeps this widget to generic actions. Widgets that show chat or agent details will follow this choice."),
                                checked = showPrivate,
                                onCheckedChange = { if (dock) dockPrivate = it else launcherPrivate = it },
                            )
                        }
                    }
                    item(key = "save") {
                        problem?.let { Footnote(it) }
                        ConduitAccentButton(
                            label = tr("Save"),
                            onClick = {
                                if (dock) {
                                    // Saving without a signed-in, unlocked account would erase the saved agents.
                                    if (scope == null || state?.scope() != scope) {
                                        problem = tr("Conduit is signed out, locked or reconnecting. Open Conduit, sign in or unlock it, then try again.")
                                        return@ConduitAccentButton
                                    }
                                    val previous = initial?.takeIf { it.scope == scope }?.bots.orEmpty()
                                    val live = state?.bots().orEmpty()
                                    if (selected.any { it !in previous && live.none(it::matches) }) {
                                        problem = tr("A chosen agent is not loaded. Open Bots in Conduit, then try again.")
                                        return@ConduitAccentButton
                                    }
                                    val selection = scope?.let { DockSelection(it, java.util.UUID.randomUUID().toString(), selected) }
                                    if (WidgetSettingsStore.saveDock(this@LauncherWidgetConfigActivity, id, settings, selection)) {
                                        AgentDockWidget.refresh(this@LauncherWidgetConfigActivity, id)
                                        finishSaved(id)
                                    } else problem = tr("Could not save this widget. Remove it and add it again.")
                                } else if (!save(id, settings)) problem = tr("Could not save this widget. Remove it and add it again.")
                            },
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        )
                    }
                }
            }
        }
    }

    /** Returns false, leaving the screen open, when the settings could not be saved. */
    internal fun save(id: Int, settings: WidgetSettings): Boolean {
        if (!WidgetSettingsStore.save(this, id, settings)) return false
        LauncherWidget.refresh(this, id)
        finishSaved(id)
        return true
    }

    private fun finishSaved(id: Int) {
        setResult(RESULT_OK, resultIntent(id))
        finish()
    }

    private fun resultIntent(id: Int) = Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
}

class AgentDockConfigActivity : LauncherWidgetConfigActivity() {
    override val dock = true
}


private val LookSaver = Saver<WidgetSettings, String>(save = { WidgetSettingsStore.encode(it) }, restore = { WidgetSettingsStore.decode(it) })

private val ACCENTS = listOf(0xFF47DFFF, 0xFF9BF66A, 0xFFFFB84D, 0xFFFF6B6B, 0xFFC792EA, 0xFFFFFFFF).map { it.toInt() }

private fun accentName(color: Int) = when (color) {
    ACCENTS[0] -> tr("Cyan")
    ACCENTS[1] -> tr("Green")
    ACCENTS[2] -> tr("Amber")
    ACCENTS[3] -> tr("Red")
    ACCENTS[4] -> tr("Violet")
    else -> tr("White")
}

@Composable
private fun PreviewSection(dock: Boolean, settings: WidgetSettings, size: PreviewSize, onSize: (PreviewSize) -> Unit, tiles: List<DockTile>) {
    val context = LocalContext.current
    ConduitSectionHeader(title = tr("Preview"), horizontalPadding = 0.dp)
    ConduitSettingsCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Choices(PreviewSize.entries, size, { it.title }, onSize)
            val build = remember(dock, settings, tiles) {
                { width: Int, height: Int ->
                    if (dock) buildDock(context, settings, width, height, tiles, null, null, null, null)
                    else LauncherWidget.build(context, width, height, settings, interactive = false)
                }
            }
            WidgetPreview(size, if (dock) size.heightDp else size.launcherHeightDp(), build)
            Footnote(tr("Simulated preview. Your launcher may crop, round or recolour the widget."))
        }
    }
}

@Composable
private fun AppearanceSection(dock: Boolean, look: WidgetSettings, onChange: (WidgetSettings) -> Unit) {
    ConduitSectionHeader(title = tr("Appearance"), horizontalPadding = 0.dp)
    ConduitSettingsCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Labeled(tr("Theme")) {
                Choices(WidgetTheme.entries, look.theme, { it.title }) {
                    onChange(look.copy(theme = it, accent = null, opacity = it.defaultOpacity, avatarShape = it.defaultShape))
                }
            }
            if (look.theme == WidgetTheme.MATERIAL_YOU) {
                SettingsSegmentedBar(
                    options = WidgetAppearance.entries,
                    selectedOption = look.appearance,
                    labelOf = { it.title },
                    onSelect = { onChange(look.copy(appearance = it)) },
                )
                Footnote(tr("Follow app uses the theme chosen in Conduit’s Appearance settings."))
            }
            if (dock) Labeled(tr("Layout")) { Choices(WidgetLayout.entries, look.layout, { it.title }) { onChange(look.copy(layout = it)) } }
            Labeled(tr("Accent color")) {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    FilterChip(selected = look.accent == null, onClick = { onChange(look.copy(accent = null)) }, label = { Text(tr("Theme default")) })
                    ACCENTS.forEach { color -> Swatch(color, look.accent == color) { onChange(look.copy(accent = color)) } }
                }
            }
            Labeled(trf("Background opacity: %s", "${look.opacity}%")) {
                Slider(
                    value = look.opacity.toFloat(),
                    onValueChange = { onChange(look.copy(opacity = it.roundToInt())) },
                    valueRange = MIN_OPACITY.toFloat()..100f,
                    modifier = Modifier.semantics { contentDescription = tr("Background opacity") },
                )
            }
            if (dock) Labeled(tr("Picture size")) { Choices(AvatarSize.entries, look.avatarSize, { it.title }) { onChange(look.copy(avatarSize = it)) } }
            Labeled(tr("Picture shape")) { Choices(AvatarShape.entries, look.avatarShape, { it.title }) { onChange(look.copy(avatarShape = it)) } }
            if (dock) {
                SettingsToggleRow(title = tr("Show header"), checked = look.showHeader, onCheckedChange = { onChange(look.copy(showHeader = it)) },
                    subtitle = tr("Shown only when the widget is tall enough."))
                SettingsToggleRow(title = tr("Show agent names"), checked = look.showNames, onCheckedChange = { onChange(look.copy(showNames = it)) })
            }
            SettingsToggleRow(title = tr("Decorative border"), checked = look.showBorder, onCheckedChange = { onChange(look.copy(showBorder = it)) })
            ConduitAccentButton(
                label = tr("Reset appearance to theme defaults"),
                onClick = { onChange(look.forTheme(look.theme)) },
                modifier = Modifier.fillMaxWidth(),
                style = AccentButtonStyle.TONAL,
            )
        }
    }
}

@Composable
private fun Labeled(title: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, style = MaterialTheme.typography.labelLarge)
        content()
    }
}

@Composable
private fun <T> Choices(options: List<T>, selected: T, label: (T) -> String, onSelect: (T) -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { FilterChip(selected = it == selected, onClick = { onSelect(it) }, label = { Text(label(it)) }) }
    }
}

/** A colour choice with a 48 dp tap target; the ring marks the current one. */
@Composable
private fun Swatch(color: Int, selected: Boolean, onClick: () -> Unit) {
    val name = accentName(color)
    Box(
        Modifier
            .size(48.dp)
            .semantics { contentDescription = name; this.selected = selected }
            .clickable(role = Role.RadioButton, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .size(32.dp)
                .clip(CircleShape)
                .background(Color(color))
                .border(if (selected) 3.dp else 1.dp, if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.outline, CircleShape),
        )
    }
}
