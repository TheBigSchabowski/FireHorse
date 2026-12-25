package repertoire.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.foundation.layout.width
import androidx.compose.ui.input.key.onPreviewKeyEvent
import repertoire.core.PenColor
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import kotlinx.coroutines.launch
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.material3.RadioButton
import repertoire.core.EngineEntry
import repertoire.core.SshAuth
import repertoire.core.SshHost
import repertoire.core.processorCount
import repertoire.core.Explorer
import repertoire.core.GameTree
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import repertoire.core.Ink
import repertoire.core.Library
import repertoire.core.Mark
import repertoire.core.Position
import repertoire.core.Settings
import repertoire.core.mcpExecutableHint
import repertoire.core.parseSquare
import kotlin.math.roundToInt

/** The preferences screen: the configuration, or the help with an optional topic open. */
sealed interface Prefs {
    data object Config : Prefs

    /** [fromConfig]: opened from a "Hilfe" button there, so going back returns to it. */
    data class Help(val topic: HelpTopic? = null, val fromConfig: Boolean = false) : Prefs
}

/** A page of the help. [touch]: only on a phone (true), only with a keyboard (false), or both (null). */
enum class HelpTopic(val title: String, val summary: String, val touch: Boolean? = null) {
    OVERVIEW("So funktioniert FireHorse", "Varianten anlegen, als Puzzle lernen, Spaced Repetition"),
    VARIANTS("Varianten anlegen und bearbeiten", "Neue Variante, Weiterführen, Durchgehen, Bearbeiten"),
    PASTE("PGN und FEN einfügen", "Zugfolgen und Stellungen von woanders übernehmen"),
    LEARNING("Lernen und Üben", "Lernen, Frei üben, Züge üben, neue Varianten pro Tag"),
    THEORY("Theorie und Lücken", "Notizen zur Variante, die beim Üben abgefragt werden"),
    BOARD("Auf dem Brett zeichnen", "Pfeile und Kreise, Zeichenmodus, Zeichnungen zum Abfragen"),
    PLAYER("Abspielen", "Eine Variante von allein durchlaufen lassen, Tempo, Wiederholen"),
    PLAYLIST("Playlists, Anpinnen, Suchen, Archiv", "Varianten nacheinander abspielen oder lernen, eigene Playlists, nach Zügen und Farbe suchen, mehrere auf einmal archivieren oder löschen"),
    HORSE("Das Pferd", "Kürzel am Handy: antippen und halten", touch = true),
    TAP_ZONES("Doppeltippen", "Bereiche des Bildschirms für Kürzel, Raster frei wählbar", touch = true),
    KEYBOARD("Tastenkürzel", "Strg+B und die übrigen Tasten, eigene Belegung", touch = false),
    LICHESS("Datenbank, Engine und Notizen", "lichess-Eröffnungsdatenbank, eigene Partien als Baum (wie openingtree), Engines wie Stockfish, eigene Eröffnungsnotizen"),
    MCP("MCP & KI-Assistenten", "FireHorse per MCP mit KI-Modellen verbinden, Repertoires automatisch bauen, Colab-GPU nutzen", touch = false),
    DATA("Speichern und Übertragen", "Wo alles liegt, Export und Import"),
    ;

    fun shownOn(isTouch: Boolean) = touch == null || touch == isTouch
}

@Composable
fun PreferencesScreen(vm: AppViewModel, prefs: Prefs, modifier: Modifier = Modifier) {
    val touch = LocalTouch.current
    Column(modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 8.dp, top = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Einstellungen", style = MaterialTheme.typography.headlineMedium, modifier = Modifier.weight(1f))
            TextButton(onClick = { vm.prefs = null }) { Text("Schließen") }
        }
        PrimaryTabRow(selectedTabIndex = if (prefs is Prefs.Help) 1 else 0) {
            Tab(prefs == Prefs.Config, onClick = vm::openConfig, text = { Text("Konfiguration") })
            Tab(prefs is Prefs.Help, onClick = { vm.openHelp() }, text = { Text("Hilfe") })
        }
        // A fresh scroll position for every page, so a help page does not open halfway down.
        key(prefs) {
            val scroll = rememberScrollState()
            var viewport by remember { mutableStateOf<LayoutCoordinates?>(null) }
            // Scrolls so that [target] sits at the top of the page.
            val scrollTo: suspend (LayoutCoordinates) -> Unit = { target ->
                viewport?.let { v -> scroll.animateScrollTo(scroll.value + v.localPositionOf(target, Offset.Zero).y.roundToInt()) }
            }
            Column(Modifier.fillMaxSize().onGloballyPositioned { viewport = it }.verticalScroll(scroll)) {
                // Lines and rows stay readable in a wide window instead of stretching across it.
                Column(Modifier.widthIn(max = 720.dp).padding(24.dp)) {
                    when {
                        prefs is Prefs.Help && prefs.topic != null -> HelpPage(vm, prefs, touch)
                        prefs is Prefs.Help -> HelpIndex(vm, touch)
                        else -> ConfigPage(vm, touch, scrollTo)
                    }
                    HorseClearance()
                }
            }
        }
    }
}

// ---- Configuration -----------------------------------------------------------------------

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ConfigPage(vm: AppViewModel, touch: Boolean, scrollTo: suspend (LayoutCoordinates) -> Unit) {
    val settings = vm.library.settings
    Section("Lernen", onHelp = { vm.openHelp(HelpTopic.LEARNING) }) {
        Text("Neue Varianten pro Tag")
        Spacer(Modifier.height(6.dp))
        Stepper(
            "${settings.newPerDay}",
            onMinus = { vm.setNewPerDay(settings.newPerDay - 5) },
            onPlus = { vm.setNewPerDay(settings.newPerDay + 5) },
            minus = "−5",
            plus = "+5",
        )
        Spacer(Modifier.height(12.dp))
        Text("Züge beim Üben")
        Spacer(Modifier.height(4.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = !settings.ownSideOnly,
                onClick = { vm.setOwnSideOnly(false) },
                label = { Text("Beide Seiten") },
            )
            FilterChip(
                selected = settings.ownSideOnly,
                onClick = { vm.setOwnSideOnly(true) },
                label = { Text("Nur eigene Seite") },
            )
        }
        Hint("Bei „Nur eigene Seite“ zieht die App die Züge der Gegenseite automatisch und fragt nur deine eigenen ab.")
    }
    Section("Abspielen", onHelp = { vm.openHelp(HelpTopic.PLAYER) }) {
        Text("Zeit pro Zug")
        Spacer(Modifier.height(6.dp))
        Stepper(
            formatSeconds(settings.playDelayMs.toLong()),
            onMinus = { vm.setPlayDelay(settings.playDelayMs - PLAY_DELAY_INCREMENT) },
            onPlus = { vm.setPlayDelay(settings.playDelayMs + PLAY_DELAY_INCREMENT) },
            minusEnabled = settings.playDelayMs > PLAY_DELAY_MIN,
            plusEnabled = settings.playDelayMs < PLAY_DELAY_MAX,
        )
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Nach dem letzten Zug von vorn beginnen", modifier = Modifier.weight(1f))
            Switch(settings.playLoop, onCheckedChange = vm::setPlayLoop)
        }
    }
    Section("lichess", onHelp = { vm.openHelp(HelpTopic.LICHESS) }) {
        LichessToken(vm, settings.lichessToken)
    }
    Section("Engines", onHelp = { vm.openHelp(HelpTopic.LICHESS) }) {
        EngineSettings(vm, settings, touch)
    }
    Section("Brett", onHelp = { vm.openHelp(HelpTopic.BOARD) }) {
        Text("Farben")
        Spacer(Modifier.height(6.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (theme in BoardTheme.entries) {
                val selected = BoardTheme.named(settings.boardTheme) == theme
                OutlinedButton(
                    onClick = { vm.setBoardTheme(theme) },
                    border = BorderStroke(if (selected) 2.dp else 1.dp, if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline),
                ) {
                    Box(Modifier.size(14.dp).background(theme.light))
                    Box(Modifier.size(14.dp).background(theme.dark))
                    Text(theme.label, Modifier.padding(start = 8.dp))
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        Text("Zeichenfarben" + if (LocalTouch.current) "" else " (${settings.shortcutLabel(Command.COLORS)})")
        PenColors(vm)
    }
    if (touch) {
        val step = settings.holdStepMs
        Section("Das Pferd", onHelp = { vm.openHelp(HelpTopic.HORSE) }) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Pferd anzeigen", modifier = Modifier.weight(1f))
                Switch(settings.horseOn, onCheckedChange = vm::setHorseOn)
            }
            if (!settings.horseOn) {
                Hint("Ohne Pferd erreichst du die Kürzel nur noch durch Doppeltippen" + (if (settings.tapZonesOn) "." else " – und das ist gerade aus. Die Einstellungen gibt es weiter auf der Startseite."))
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Unten links statt rechts", modifier = Modifier.weight(1f))
                    Switch(settings.horseLeft, onCheckedChange = vm::setHorseLeft)
                }
                Spacer(Modifier.height(8.dp))
                Text("Haltezeit pro Schritt")
                Spacer(Modifier.height(6.dp))
                Stepper(
                    formatSeconds(step.toLong()),
                    onMinus = { vm.setHoldStep(step - HOLD_STEP_INCREMENT) },
                    onPlus = { vm.setHoldStep(step + HOLD_STEP_INCREMENT) },
                    minusEnabled = step > HOLD_STEP_MIN,
                    plusEnabled = step < HOLD_STEP_MAX,
                )
                Hint(
                    Command.entries.filter { (it.holdSteps ?: 0) > 0 }
                        .joinToString(", ") { "${it.short} nach ${formatSeconds(it.holdSteps!!.toLong() * step)}" } + ".",
                )
            }
        }
        Section("Doppeltippen", onHelp = { vm.openHelp(HelpTopic.TAP_ZONES) }) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Zweimal auf eine freie Stelle tippen führt ein Kürzel aus", modifier = Modifier.weight(1f))
                Switch(settings.tapZonesOn, onCheckedChange = vm::setTapZonesOn)
            }
            if (settings.tapZonesOn) {
                Spacer(Modifier.height(8.dp))
                Text("Spalten")
                Spacer(Modifier.height(6.dp))
                Stepper(
                    "${settings.tapCols}",
                    onMinus = { vm.setTapGrid(settings.tapCols - 1, settings.tapRows) },
                    onPlus = { vm.setTapGrid(settings.tapCols + 1, settings.tapRows) },
                    minusEnabled = settings.tapCols > 1,
                    plusEnabled = settings.tapCols < TAP_COLS_MAX,
                )
                Spacer(Modifier.height(8.dp))
                Text("Reihen")
                Spacer(Modifier.height(6.dp))
                Stepper(
                    "${settings.tapRows}",
                    onMinus = { vm.setTapGrid(settings.tapCols, settings.tapRows - 1) },
                    onPlus = { vm.setTapGrid(settings.tapCols, settings.tapRows + 1) },
                    minusEnabled = settings.tapRows > 1,
                    plusEnabled = settings.tapRows < TAP_ROWS_MAX,
                )
                Spacer(Modifier.height(8.dp))
                Hint("Der Bildschirm in ${settings.zones.size} Bereich(en). Antippen, um festzulegen, was ein Bereich macht:")
                Spacer(Modifier.height(8.dp))
                ZoneGrid(settings, onPick = vm::setTapZone)
            }
        }
    } else {
        // Ctrl+B with a free key opens the configuration right here, once it is known where "here" is.
        var keysAt by remember { mutableStateOf<LayoutCoordinates?>(null) }
        val placed = keysAt != null
        LaunchedEffect(vm.showKeys, placed) {
            val at = keysAt
            if (vm.showKeys && at != null) {
                scrollTo(at)
                vm.showKeys = false
            }
        }
        Column(Modifier.onGloballyPositioned { keysAt = it }) { KeySettings(vm, settings) }
    }
    if (!touch) {
        Section("MCP (KI-Steuerung)", onHelp = { vm.openHelp(HelpTopic.MCP) }) {
            val exe = remember { mcpExecutableHint().ifBlank { "/opt/firehorse/bin/FireHorse" } }
            val mcpJson = remember(exe) {
                """
                {
                  "mcpServers": {
                    "firehorse": {
                      "command": "$exe",
                      "args": ["--mcp"]
                    }
                  }
                }
                """.trimIndent()
            }
            var copiedNotice by remember { mutableStateOf<String?>(null) }
            Hint(
                "FireHorse bringt einen eingebauten MCP-Server (--mcp) mit. Damit können KI-Assistenten " +
                    "(z. B. Claude Desktop, Claude Code, Gemini/Antigravity, Cursor) direkt auf deine Varianten, " +
                    "die lichess-Datenbank und deine Engines zugreifen und im Hintergrund ganze Eröffnungsbäume bauen. " +
                    "Änderungen erscheinen live hier im offenen Fenster.",
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = mcpJson,
                onValueChange = {},
                readOnly = true,
                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                modifier = Modifier.fillMaxWidth(),
            )
            vm.copyToClipboard?.let { copy ->
                Spacer(Modifier.height(6.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    OutlinedButton(onClick = {
                        copy(mcpJson)
                        copiedNotice = "MCP-Konfiguration kopiert."
                    }) { Text("JSON kopieren") }
                    OutlinedButton(onClick = {
                        copy("$exe --mcp")
                        copiedNotice = "Startbefehl kopiert."
                    }) { Text("Befehl kopieren") }
                }
            }
            copiedNotice?.let {
                Spacer(Modifier.height(4.dp))
                Hint(it)
            }
        }
    }
    Section("Daten", onHelp = { vm.openHelp(HelpTopic.DATA) }, last = true) {
        Hint("Gespeichert in: ${vm.dataLocation}")
        if (vm.canTransfer) {
            Spacer(Modifier.height(8.dp))
            Text("Varianten und Lernstand übertragen")
            Spacer(Modifier.height(6.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { vm.export() }, enabled = vm.library.variants.isNotEmpty()) { Text("Alle exportieren") }
                OutlinedButton(onClick = vm::import) { Text("Importieren") }
            }
            vm.message?.let {
                Spacer(Modifier.height(6.dp))
                Text(it, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

/** After a file is opened: add its variants to the ones there are, or delete those and keep only the file's. */
@Composable
internal fun ImportChoice(vm: AppViewModel, file: AppViewModel.PendingImport, have: Int) {
    val openingsText = if (file.openings.isNotEmpty()) {
        val shown = file.openings.take(3).joinToString(", ")
        val more = if (file.openings.size > 3) ", …" else ""
        " ($shown$more)"
    } else {
        ""
    }
    AlertDialog(
        onDismissRequest = vm::cancelImport,
        title = { Text("Importieren") },
        text = {
            Column {
                Text("Die Datei hat ${file.variants} Variante(n)$openingsText. Du hast gerade $have.")
                Spacer(Modifier.height(10.dp))
                Text("Dazunehmen", fontWeight = FontWeight.Bold)
                Hint("Die Varianten der Datei kommen dazu, deine bleiben. Eine, die es schon gibt, wird aktualisiert.")
                Spacer(Modifier.height(8.dp))
                Text("Ersetzen", fontWeight = FontWeight.Bold, color = Color(0xFFE57373))
                Hint(
                    "Alle deine Varianten werden mit ihrem Lernstand gelöscht, danach gibt es nur noch die aus der Datei. " +
                        "Notizen, Einstellungen und Playlists bleiben (Playlists ohne die gelöschten Varianten).",
                )
            }
        },
        confirmButton = { Button(onClick = { vm.finishImport(replace = false) }) { Text("Dazunehmen") } },
        dismissButton = {
            Row {
                TextButton(onClick = vm::cancelImport) { Text("Abbrechen") }
                TextButton(onClick = { vm.finishImport(replace = true) }) { Text("Ersetzen", color = Color(0xFFE57373)) }
            }
        },
    )
}

/** The personal lichess API token for the opening database, hidden unless asked to show it. */
@Composable
private fun LichessToken(vm: AppViewModel, saved: String) {
    var text by remember { mutableStateOf(saved) }
    var shown by remember { mutableStateOf(false) }
    Hint(
        "Für die Eröffnungsdatenbank (" + (if (LocalTouch.current) "Kürzel „Datenbank“" else vm.library.settings.shortcutLabel(Command.EXPLORER)) +
            ") will lichess einen persönlichen API-Schlüssel. Auf ${Explorer.TOKEN_PAGE} einen neuen anlegen – kein Häkchen nötig – und hier einfügen. " +
            "Er bleibt auf diesem Gerät und kommt nicht mit in Exporte.",
    )
    Spacer(Modifier.height(8.dp))
    OutlinedTextField(
        text,
        {
            text = it
            vm.setLichessToken(it)
        },
        label = { Text("API-Schlüssel (lip_…)") },
        singleLine = true,
        visualTransformation = if (shown) VisualTransformation.None else PasswordVisualTransformation(),
        modifier = Modifier.typing(vm).fillMaxWidth().onPreviewKeyEvent(vm.shortcutKeys::handle),
    )
    TextButton(onClick = { shown = !shown }, enabled = text.isNotEmpty()) { Text(if (shown) "Verbergen" else "Anzeigen") }
}

/**
 * Local engines (on desktop) and remote UCI engines running on coupled SSH computers (on phone and
 * desktop). Nothing is downloaded automatically; an engine is any UCI binary locally or via SSH.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EngineSettings(vm: AppViewModel, settings: Settings, touch: Boolean) {
    val scope = rememberCoroutineScope()
    var path by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    fun addLocal(p: String) {
        busy = true
        error = null
        scope.launch {
            try {
                vm.addEngine(p)
                path = ""
            } catch (e: IllegalStateException) {
                error = e.message
            } finally {
                busy = false
            }
        }
    }
    Hint(
        if (touch) {
            "Kopple unten deinen Mac oder PC per SSH, um dort installierte UCI-Engines (z. B. Stockfish) direkt am Handy zu nutzen. " +
                "Im Kürzel-Menü („Engine“) startet sie die Analyse."
        } else {
            "Eine Engine ist ein UCI-Programm auf diesem Computer (oder ein Startbefehl/Wrapper, z. B. für Google Colab), z. B. Stockfish oder Lc0. " +
                "Gib den Pfad oder Befehl an oder leg sie in ${vm.engineFolder}. ${settings.shortcutLabel(Command.ENGINE)} startet die Analyse."
        },
    )
    Spacer(Modifier.height(8.dp))
    val chosen = settings.chosenEngine
    for (e in settings.engines) {
        val host = e.sshHostId?.let { id -> settings.sshHosts.firstOrNull { it.id == id } }
        Row(verticalAlignment = Alignment.CenterVertically) {
            RadioButton(selected = e == chosen, onClick = { vm.chooseEngine(e.id) })
            Column(Modifier.weight(1f)) {
                Text(e.name)
                Hint(if (host != null) "SSH · ${host.addressLabel} · ${e.path}" else e.path)
            }
            TextButton(onClick = { vm.removeEngine(e.id) }) { Text("Entfernen") }
        }
        // Each engine works its own way; the chosen one shows how.
        if (e == chosen) EngineOptions(vm, e)
    }
    if (!touch) {
        val found = remember(settings.engines) { vm.enginesInFolder() }
        for (f in found) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Im Ordner: " + f.substringAfterLast('/'))
                    Hint(f)
                }
                TextButton(onClick = { addLocal(f) }, enabled = !busy) { Text("Hinzufügen") }
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                path,
                {
                    path = it
                    error = null
                },
                label = { Text("Pfad oder Befehl zur Engine") },
                placeholder = { Text("/Pfad/zu/stockfish oder colab-uci-wrapper.sh") },
                singleLine = true,
                isError = error != null,
                modifier = Modifier.typing(vm).weight(1f).onPreviewKeyEvent(vm.shortcutKeys::handle),
            )
            Spacer(Modifier.width(8.dp))
            Button(onClick = { addLocal(path) }, enabled = path.isNotBlank() && !busy) { Text(if (busy) "Prüfe …" else "Hinzufügen") }
        }
        error?.let { Text(it, color = Color(0xFFE57373), style = MaterialTheme.typography.bodyMedium) }
    }
    Spacer(Modifier.height(16.dp))
    SshEnginesSection(vm, settings)
}

/**
 * Coupling remote computers over SSH: pair with password (optionally auto-installing an app
 * Ed25519 key so no password is stored), app key, or custom private key, verify TOFU fingerprint,
 * and add discovered or manual remote UCI engines.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SshEnginesSection(vm: AppViewModel, settings: Settings) {
    val scope = rememberCoroutineScope()
    var formOpen by remember { mutableStateOf(settings.sshHosts.isEmpty()) }

    Text("Geräte über SSH koppeln", style = MaterialTheme.typography.titleMedium)
    Spacer(Modifier.height(4.dp))
    Hint(
        "So rechnet dein Mac oder Linux-PC die Züge für dein Handy. Dort einmal SSH einschalten – am Mac unter " +
            "Systemeinstellungen → Allgemein → Teilen „Entfernte Anmeldung“, unter Linux mit " +
            "„sudo systemctl enable --now sshd“ (Ubuntu/Debian: „ssh“) – und hier die IP oder den Namen " +
            "(z. B. mein-mac.local) mit deinem Benutzernamen und Passwort angeben. Das Passwort braucht FireHorse nur " +
            "einmal: es legt einen eigenen Schlüssel ab und meldet sich danach damit an. Beide Geräte müssen im " +
            "selben WLAN sein und der Rechner wach. Windows-PCs gehen nicht.",
    )
    Spacer(Modifier.height(8.dp))

    for (host in settings.sshHosts) {
        SshHostCard(vm, host)
        Spacer(Modifier.height(10.dp))
    }

    if (!formOpen) {
        OutlinedButton(onClick = { formOpen = true }) { Text("+ Gerät per SSH koppeln") }
    } else {
        var name by remember { mutableStateOf("") }
        var hostAddr by remember { mutableStateOf("") }
        var portText by remember { mutableStateOf("22") }
        var user by remember { mutableStateOf("") }
        var auth by remember { mutableStateOf(SshAuth.PASSWORD) }
        var password by remember { mutableStateOf("") }
        var showPassword by remember { mutableStateOf(false) }
        var installAppKey by remember { mutableStateOf(true) }
        var customPrivateKey by remember { mutableStateOf("") }
        var passphrase by remember { mutableStateOf("") }
        var busy by remember { mutableStateOf(false) }
        var error by remember { mutableStateOf<String?>(null) }

        OutlinedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp)) {
                Text("Neues SSH-Gerät koppeln", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    name,
                    { name = it; error = null },
                    label = { Text("Name (optional)") },
                    placeholder = { Text("Mein Mac") },
                    singleLine = true,
                    modifier = Modifier.typing(vm).fillMaxWidth().onPreviewKeyEvent(vm.shortcutKeys::handle),
                )
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        hostAddr,
                        { hostAddr = it; error = null },
                        label = { Text("Host / IP") },
                        placeholder = { Text("192.168.178.25 oder Mac.local") },
                        singleLine = true,
                        modifier = Modifier.typing(vm).weight(1f).onPreviewKeyEvent(vm.shortcutKeys::handle),
                    )
                    OutlinedTextField(
                        portText,
                        { portText = it.filter(Char::isDigit); error = null },
                        label = { Text("Port") },
                        singleLine = true,
                        modifier = Modifier.typing(vm).width(84.dp).onPreviewKeyEvent(vm.shortcutKeys::handle),
                    )
                }
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(
                    user,
                    { user = it; error = null },
                    label = { Text("Benutzername") },
                    placeholder = { Text("z. B. dein Mac-Kurzname (whoami)") },
                    singleLine = true,
                    modifier = Modifier.typing(vm).fillMaxWidth().onPreviewKeyEvent(vm.shortcutKeys::handle),
                )
                Spacer(Modifier.height(8.dp))
                Text("Anmeldung", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(selected = auth == SshAuth.PASSWORD, onClick = { auth = SshAuth.PASSWORD; error = null }, label = { Text("Passwort") })
                    FilterChip(selected = auth == SshAuth.APP_KEY, onClick = { auth = SshAuth.APP_KEY; error = null }, label = { Text("App-Schlüssel") })
                    FilterChip(selected = auth == SshAuth.CUSTOM_KEY, onClick = { auth = SshAuth.CUSTOM_KEY; error = null }, label = { Text("Eigener Schlüssel") })
                }
                Spacer(Modifier.height(6.dp))
                when (auth) {
                    SshAuth.PASSWORD -> {
                        OutlinedTextField(
                            password,
                            { password = it; error = null },
                            label = { Text("Passwort") },
                            singleLine = true,
                            visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                            trailingIcon = {
                                TextButton(onClick = { showPassword = !showPassword }) { Text(if (showPassword) "Verbergen" else "Zeigen") }
                            },
                            modifier = Modifier.typing(vm).fillMaxWidth().onPreviewKeyEvent(vm.shortcutKeys::handle),
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = installAppKey, onCheckedChange = { installAppKey = it })
                            Text(
                                "SSH-Schlüssel automatisch hinterlegen (Passwort nicht speichern)",
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f).clickable { installAppKey = !installAppKey },
                            )
                        }
                    }
                    SshAuth.APP_KEY -> {
                        val pubKey = remember { vm.ensureAppSshKey() }
                        Hint("Füge diesen öffentlichen Schlüssel auf dem Zielgerät in ~/.ssh/authorized_keys ein:")
                        Spacer(Modifier.height(4.dp))
                        Text(
                            pubKey,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.fillMaxWidth()
                                .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(6.dp))
                                .padding(8.dp),
                        )
                        vm.copyToClipboard?.let { copy ->
                            TextButton(onClick = { copy(pubKey); vm.flash = "Öffentlicher SSH-Schlüssel kopiert." }) {
                                Text("Öffentlichen Schlüssel kopieren")
                            }
                        }
                    }
                    SshAuth.CUSTOM_KEY -> {
                        OutlinedTextField(
                            customPrivateKey,
                            { customPrivateKey = it; error = null },
                            label = { Text("Privater OpenSSH-Schlüssel") },
                            placeholder = { Text("-----BEGIN OPENSSH PRIVATE KEY-----") },
                            minLines = 3,
                            maxLines = 6,
                            modifier = Modifier.typing(vm).fillMaxWidth().onPreviewKeyEvent(vm.shortcutKeys::handle),
                        )
                        Spacer(Modifier.height(6.dp))
                        OutlinedTextField(
                            passphrase,
                            { passphrase = it; error = null },
                            label = { Text("Passphrase (falls vorhanden)") },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier.typing(vm).fillMaxWidth().onPreviewKeyEvent(vm.shortcutKeys::handle),
                        )
                    }
                }
                error?.let {
                    Spacer(Modifier.height(6.dp))
                    Text(it, color = Color(0xFFE57373), style = MaterialTheme.typography.bodyMedium)
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        enabled = !busy && hostAddr.isNotBlank() && user.isNotBlank(),
                        onClick = {
                            busy = true
                            error = null
                            scope.launch {
                                try {
                                    vm.pairSshHost(
                                        name = name,
                                        host = hostAddr,
                                        port = portText.toIntOrNull() ?: 22,
                                        user = user,
                                        auth = auth,
                                        password = password,
                                        privateKey = customPrivateKey,
                                        passphrase = passphrase,
                                        installAppKeyWithPassword = auth == SshAuth.PASSWORD && installAppKey,
                                    )
                                    name = ""
                                    hostAddr = ""
                                    portText = "22"
                                    user = ""
                                    password = ""
                                    customPrivateKey = ""
                                    passphrase = ""
                                    formOpen = false
                                } catch (e: IllegalStateException) {
                                    error = e.message
                                } finally {
                                    busy = false
                                }
                            }
                        },
                    ) {
                        Text(if (busy) "Verbinde …" else "Koppeln & suchen")
                    }
                    if (settings.sshHosts.isNotEmpty()) {
                        TextButton(onClick = { formOpen = false }, enabled = !busy) { Text("Abbrechen") }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SshHostCard(vm: AppViewModel, host: SshHost) {
    val scope = rememberCoroutineScope()
    var busy by remember(host.id) { mutableStateOf(false) }
    var error by remember(host.id) { mutableStateOf<String?>(null) }
    var manualPath by remember(host.id) { mutableStateOf("") }
    var confirmRemove by remember(host.id) { mutableStateOf(false) }

    val authLabel = when (host.auth) {
        SshAuth.PASSWORD -> "Passwort"
        SshAuth.APP_KEY -> "App-Schlüssel"
        SshAuth.CUSTOM_KEY -> "Eigener Schlüssel"
    }

    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(host.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Hint("${host.addressLabel} · $authLabel · ${host.cores} Kerne")
                    if (host.fingerprint.isNotBlank()) {
                        Hint("Fingerabdruck: ${host.fingerprint}")
                    }
                }
                TextButton(
                    enabled = !busy,
                    onClick = {
                        busy = true
                        error = null
                        scope.launch {
                            try {
                                vm.refreshSshHost(host.id)
                            } catch (e: IllegalStateException) {
                                error = e.message
                            } finally {
                                busy = false
                            }
                        }
                    },
                ) { Text(if (busy) "Suche …" else "Engines suchen") }
                if (confirmRemove) {
                    TextButton(onClick = { vm.removeSshHost(host.id) }) { Text("Wirklich trennen", color = Color(0xFFE57373)) }
                    TextButton(onClick = { confirmRemove = false }) { Text("Nein") }
                } else {
                    TextButton(onClick = { confirmRemove = true }, enabled = !busy) { Text("Trennen") }
                }
            }

            val offered = vm.remoteEnginesToOffer(host.id)
            for (remotePath in offered) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Gefunden: " + remotePath.substringAfterLast('/'), style = MaterialTheme.typography.bodyMedium)
                        Hint(remotePath)
                    }
                    TextButton(
                        enabled = !busy,
                        onClick = {
                            busy = true
                            error = null
                            scope.launch {
                                try {
                                    vm.addRemoteEngine(host.id, remotePath)
                                } catch (e: IllegalStateException) {
                                    error = e.message
                                } finally {
                                    busy = false
                                }
                            }
                        },
                    ) { Text("Hinzufügen") }
                }
            }

            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    manualPath,
                    { manualPath = it; error = null },
                    label = { Text("Pfad auf ${host.name}") },
                    placeholder = { Text("/opt/homebrew/bin/stockfish") },
                    singleLine = true,
                    modifier = Modifier.typing(vm).weight(1f).onPreviewKeyEvent(vm.shortcutKeys::handle),
                )
                Spacer(Modifier.width(8.dp))
                OutlinedButton(
                    enabled = manualPath.isNotBlank() && !busy,
                    onClick = {
                        busy = true
                        error = null
                        scope.launch {
                            try {
                                vm.addRemoteEngine(host.id, manualPath)
                                manualPath = ""
                            } catch (e: IllegalStateException) {
                                error = e.message
                            } finally {
                                busy = false
                            }
                        }
                    },
                ) { Text("Hinzufügen") }
            }
            error?.let {
                Spacer(Modifier.height(4.dp))
                Text(it, color = Color(0xFFE57373), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

/** How hard one engine works: lines, depth, threads, hash; each by − and + or typed. */
@Composable
private fun EngineOptions(vm: AppViewModel, e: EngineEntry) {
    val cores = vm.engineCores(e)
    val host = e.sshHostId?.let { id -> vm.library.settings.sshHosts.firstOrNull { it.id == id } }
    Column(Modifier.padding(start = 48.dp, bottom = 12.dp)) {
        Text("Linien")
        NumberStepper(
            vm, e.lines, ENGINE_LINES, onValue = { vm.setEngineLines(e.id, it) },
            onMinus = { vm.setEngineLines(e.id, e.lines - 1) }, onPlus = { vm.setEngineLines(e.id, e.lines + 1) },
        )
        Spacer(Modifier.height(8.dp))
        Text("Tiefe")
        NumberStepper(
            vm, e.depth, ENGINE_DEPTH, onValue = { vm.setEngineDepth(e.id, it) },
            onMinus = { vm.stepEngineDepth(e.id, -1) }, onPlus = { vm.stepEngineDepth(e.id, 1) },
            zeroLabel = "unbegrenzt", fieldWidth = 120,
        )
        Hint(
            "Leer (unbegrenzt) rechnet die Engine weiter, bis sich die Stellung ändert; mit einer Tiefe hört sie dort auf und die Linien bleiben stehen. " +
                "− und + springen in Schritten, eintippen geht jede Tiefe bis ${ENGINE_DEPTH.last}.",
        )
        Spacer(Modifier.height(8.dp))
        Text("Threads (Prozessorkerne)")
        NumberStepper(
            vm, e.threads, engineThreads(e.threads, cores), onValue = { vm.setEngineThreads(e.id, it) },
            onMinus = { vm.setEngineThreads(e.id, e.threads - 1) }, onPlus = { vm.setEngineThreads(e.id, e.threads + 1) },
        )
        Hint(
            (if (host != null) "${host.name} hat $cores Kerne. " else "Dieser Computer hat $cores Kerne. ") +
                "Alle zu nehmen macht die Engine am schnellsten, lässt aber für anderes wenig übrig; ${maxOf(1, cores - 2)} ist ein guter Wert.",
        )
        Spacer(Modifier.height(8.dp))
        Text("Hash (Speicher)")
        NumberStepper(
            vm, e.hashMb, ENGINE_HASH_MB, onValue = { vm.setEngineHash(e.id, it) },
            onMinus = { vm.setEngineHash(e.id, e.hashMb / 2) }, onPlus = { vm.setEngineHash(e.id, e.hashMb * 2) },
            unit = "MB",
        )
        Hint("− und + halbieren und verdoppeln. Mehr Hash hilft vor allem bei großen Tiefen; mehr als die Hälfte des Arbeitsspeichers lohnt sich nicht.")
    }
}

/** The keys: Ctrl+B and its letters, and the single keys while drawing. */
@Composable
private fun KeySettings(vm: AppViewModel, settings: Settings) {
    Section("Tastenkürzel", onHelp = { vm.openHelp(HelpTopic.KEYBOARD) }) {
        Hint(
            "Erst ${settings.prefixLabel}, dann die Taste. Zum Ändern auf eine Taste klicken und die neue drücken " +
                "(Esc bricht ab). Ist sie schon vergeben, tauschen die beiden. Ein freier Buchstabe nach ${settings.prefixLabel} führt hierher.",
        )
        Spacer(Modifier.height(8.dp))
        KeyRow("Präfix: Strg + …", settings.prefixKey.uppercase(), vm, KeyTarget.Prefix)
        for (command in Command.entries) KeyRow(command.label, settings.keyOf(command).toString(), vm, KeyTarget.Of(command))
        Spacer(Modifier.height(12.dp))
        Text("Beim Zeichnen (ohne ${settings.prefixLabel})")
        Hint("Gelten nur, solange gezeichnet wird; dann ist jede Taste allein ein Befehl. Esc beendet das Zeichnen immer.")
        Spacer(Modifier.height(4.dp))
        for (draw in DrawKey.entries) KeyRow(draw.label, settings.drawKeyOf(draw).toString(), vm, KeyTarget.Draw(draw))
        Spacer(Modifier.height(4.dp))
        TextButton(onClick = vm::resetKeys, enabled = settings.keysChanged) { Text("Standard wiederherstellen") }
    }
}

/** One configurable key: a click, then the next key press sets it. */
@Composable
private fun KeyRow(label: String, key: String, vm: AppViewModel, target: KeyTarget) {
    val waiting = vm.keyCapture == target
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, modifier = Modifier.weight(1f))
        OutlinedButton(
            onClick = { vm.keyCapture = if (waiting) null else target },
            border = BorderStroke(1.dp, if (waiting) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline),
            modifier = Modifier.widthIn(min = 120.dp),
        ) {
            Text(
                if (waiting) "Taste drücken …" else key,
                fontFamily = FontFamily.Monospace,
                fontWeight = if (waiting) FontWeight.Normal else FontWeight.Bold,
            )
        }
    }
}

/** A group of settings with a link to the help page that explains it. */
@Composable
private fun Section(title: String, onHelp: () -> Unit, last: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
        TextButton(onClick = onHelp) { Text("Hilfe") }
    }
    Spacer(Modifier.height(4.dp))
    Column(content = content)
    if (!last) {
        Spacer(Modifier.height(20.dp))
        HorizontalDivider()
        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun Stepper(
    value: String,
    onMinus: () -> Unit,
    onPlus: () -> Unit,
    minus: String = "−",
    plus: String = "+",
    minusEnabled: Boolean = true,
    plusEnabled: Boolean = true,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedButton(onClick = onMinus, enabled = minusEnabled) { Text(minus) }
        Text(value, modifier = Modifier.padding(horizontal = 16.dp))
        OutlinedButton(onClick = onPlus, enabled = plusEnabled) { Text(plus) }
    }
}

/** The six zones as on the screen; with [onPick] each one can be given a shortcut. */
@Composable
private fun ZoneGrid(settings: Settings, onPick: ((TapZone, Command?) -> Unit)?) {
    Column(
        Modifier.widthIn(max = 360.dp).fillMaxWidth()
            .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(12.dp))
            .padding(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        for (row in 0 until settings.tapRows) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (column in 0 until settings.tapCols) {
                    val zone = TapZone(column, row)
                    ZoneTile(zone.label(settings.tapCols, settings.tapRows), settings.commandAt(zone), zone, onPick, Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun ZoneTile(label: String, command: Command?, zone: TapZone, onPick: ((TapZone, Command?) -> Unit)?, modifier: Modifier) {
    var open by remember { mutableStateOf(false) }
    Box(
        modifier.height(64.dp)
            .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(8.dp))
            .then(if (onPick != null) Modifier.clickable { open = true } else Modifier)
            .padding(horizontal = 10.dp, vertical = 8.dp),
    ) {
        Column {
            Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                command?.short ?: "—",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = if (command != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (onPick != null) {
            DropdownMenu(open, onDismissRequest = { open = false }) {
                DropdownMenuItem(text = { Text("Nichts") }, onClick = { onPick(zone, null); open = false })
                for (c in Command.entries) {
                    DropdownMenuItem(text = { Text(c.label) }, onClick = { onPick(zone, c); open = false })
                }
            }
        }
    }
}

// ---- Help ----------------------------------------------------------------------------------

@Composable
private fun HelpIndex(vm: AppViewModel, touch: Boolean) {
    Para(
        "FireHorse trainiert Eröffnungen als Puzzle. Hier steht, wie alles funktioniert – " +
            "such dir ein Thema aus. In der Konfiguration führt „Hilfe“ neben jedem Bereich direkt zur passenden Seite.",
    )
    Spacer(Modifier.height(8.dp))
    for (topic in HelpTopic.entries.filter { it.shownOn(touch) }) {
        Card(Modifier.fillMaxWidth().padding(vertical = 4.dp).clickable { vm.openHelp(topic) }) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                Text(topic.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text(topic.summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun HelpPage(vm: AppViewModel, prefs: Prefs.Help, touch: Boolean) {
    val topic = prefs.topic ?: return
    val settings = vm.library.settings
    TextButton(onClick = vm::prefsBack) { Text(if (prefs.fromConfig) "← Konfiguration" else "← Alle Themen") }
    Text(topic.title, style = MaterialTheme.typography.headlineSmall)
    Spacer(Modifier.height(12.dp))
    when (topic) {
        HelpTopic.OVERVIEW -> {
            Para(
                "Du legst Varianten selbst an: die Züge vom Start bis zu einer Stellung, dazu Eröffnung und Namen " +
                    "(„Sizilianisch“ / „Scheveningen“).",
            )
            Para(
                "Beim Üben steht nur der Name auf einer schwarzen Tafel, und du spielst vom Start, bis die Stellung auf dem Brett steht – " +
                    "wahlweise beide Seiten oder nur deine eigene Seite (die Gegenseite zieht dann automatisch). " +
                    "Jede Zugfolge zählt, die in deinen Varianten vorkommt, also auch Zugumstellungen.",
            )
            Para(
                "Wann eine Variante wieder drankommt, rechnet die App mit Spaced Repetition (FSRS) aus: was sitzt, " +
                    "kommt erst in Tagen oder Wochen wieder, was wackelt, bald.",
            )
            SubHeading("Loslegen")
            Para("1.  „+ Neue Variante“ oder „PGN/FEN einfügen“ auf der Startseite.")
            Para("2.  Züge spielen, Eröffnung und Namen eintragen, speichern.")
            Para("3.  „Lernen“ fragt ab, was heute dran ist.")
            Para(
                if (touch) {
                    "Kürzel erreichst du am Handy über das Pferd unten rechts und durch Doppeltippen auf eine freie Stelle."
                } else {
                    "Kürzel erreichst du mit ${settings.prefixLabel} und einer Taste; ${settings.shortcutLabel(Command.SHORTCUTS)} zeigt alle."
                },
            )
        }
        HelpTopic.VARIANTS -> {
            Bullet("+ Neue Variante", "Züge vom Start bis zur Stellung spielen, Eröffnung und Namen eintragen, die Farbe wählen, mit der du spielst, speichern.")
            Bullet("Weiterführen", "übernimmt die Züge einer vorhandenen Variante, dann hängst du nur noch an, was anders ist.")
            Bullet(
                "Durchgehen",
                "öffnet die Variante am Start. Mit |◀ ◀ ▶ ▶| oder einem Tipp auf einen Zug in der Liste gehst du die Züge durch – die Variante bleibt dabei, wie sie ist. " +
                    "Ein anderer Zug auf dem Brett öffnet einen Nebenstrang nur zum Anschauen; „↩ Zurück zur Variante“" +
                    (if (touch) "" else " oder Strg+B Enter") + " führt zurück, „Züge bearbeiten“ wechselt ins Bearbeiten.",
            )
            Bullet("Bearbeiten", "dasselbe Brett, nur gleich bei der Endstellung. Ein anderer Zug mitten in der Variante ersetzt ab dort den Rest, „Ab hier kürzen“ wirft ihn ohne Ersatz weg, „Zug zurück“ nimmt den letzten zurück.")
            Para("Geänderte Züge sind ein neues Puzzle: der Lernstand dieser Variante fängt von vorn an.")
            Para(
                "Eine neue Variante geht auch mitten in einem Puzzle (Kürzel „Neue Variante“): sie legt sich darüber, " +
                    "nach Speichern oder Abbrechen geht es mit dem Puzzle weiter. Eine angefangene Variante wird dabei nie überschrieben.",
            )
        }
        HelpTopic.PASTE -> {
            Para("„PGN/FEN einfügen“ übernimmt eine Zugfolge oder Stellung, die du irgendwo gefunden hast. Einfach ins Feld einfügen – " + if (touch) "lange drücken, dann „Einfügen“." else "Cmd/Strg+V.")
            Bullet("PGN", "daraus wird die Hauptvariante. Kopfzeilen, Kommentare {…}, Nebenvarianten (…), !? und $1 und das Ergebnis fallen weg; „Opening“/„Variation“ aus dem Kopf füllen die Namen, und wer den letzten Zug gemacht hat, ist die Seite, die du spielst.")
            Bullet("FEN", "daraus wird die Stellung, ab der die Variante beginnt. Du spielst von dort die Züge, die du üben willst, und trainierst sie später auch ab dort.")
            Bullet("Zugliste", "„e4 c5 Nf3“ geht genauso.")
            Para("Das Eingefügte landet erst im Editor: durchgehen, mit „Ab hier kürzen“ zuschneiden, benennen, speichern.")
        }
        HelpTopic.LEARNING -> {
            Bullet("Lernen", "die heute fälligen Varianten und ein paar neue, mit Wertung.")
            Bullet("Frei üben", "alle Varianten gemischt, ohne Wertung.")
            Bullet("Üben", "bei einer Variante: nur diese.")
            Bullet("Züge üben", "die Stellungen einer Variante gemischt, jeweils nur den nächsten Zug finden.")
            Bullet(
                "Beide Seiten / Nur eigene Seite",
                "direkt auf der Startseite oder beim Üben umschaltbar. Bei „Nur eigene Seite“ zieht die App die Züge der Gegenseite automatisch nach und fragt nur deine Farbe (wie in der Variante unter „Ich spiele“ gewählt).",
            )
            Para("Wie viele neue Varianten pro Tag dazukommen, stellst du in der Konfiguration ein – gerade sind es ${settings.newPerDay}.")
            SubHeading("Während eines Puzzles")
            Bullet("Zielstellung zeigen", "blendet die gesuchte Stellung als Hilfe ein.")
            Bullet("↺ Nochmal von vorn", "setzt das Brett zurück; Fehler von vorher zählen trotzdem.")
            Bullet("Falscher Zug", "wird korrigiert, und die Variante kommt bald wieder. Ein Zug aus einer anderen gespeicherten Variante gibt nur einen Hinweis.")
            Bullet("Gut / Weiter", "am Ende: „Gut“, oder „Weiter“ nach einem Fehler." + if (touch) "" else " Am Computer gehen auch Enter und Leertaste.")
            Bullet("Variante nicht mehr abfragen", "pausiert sie; „Wieder abfragen“ auf der Startseite holt sie zurück.")
            ConfigButton(vm, "Neue pro Tag einstellen")
        }
        HelpTopic.THEORY -> {
            Para(
                "Im Editor öffnet „✎ Theorie“" + (if (touch) "" else " (Cmd/Strg+T)") + " ein Textfeld für Notizen zur Variante. " +
                    "Nach dem Lösen des Puzzles erscheinen sie unter dem Brett, mit ein paar Besonderheiten:",
            )
            Bullet("((e6))", "wird zur Lücke: nach dem Lösen trägst du ein, was dort stand, und „Prüfen“ zeigt, ob es stimmt.")
            Bullet("((Nfd7|Sfd7::Springer))", "„|“ trennt Antworten, die alle zählen; nach „::“ steht ein Hinweis, der in der leeren Lücke erscheint.")
            Bullet("@8. Ng4", "wird ein Link, der das Brett nach diesem Zug zeigt.")
            if (!touch) Bullet("8 + Tab", "ergänzt „@8. …“ mit dem weißen Zug der Variante, nochmal Tab für den schwarzen.")
            Bullet("Züge üben", "fragt keine Theorie ab, nur den nächsten Zug.")
        }
        HelpTopic.BOARD -> {
            Bullet(
                "Pfeile und Kreise",
                "ein Feld lange gedrückt halten und auf ein anderes ziehen malt einen Pfeil, loslassen auf demselben Feld kreist es ein" +
                    (if (touch) "." else "; am Computer geht auch die rechte Maustaste.") +
                    " Derselbe Pfeil nochmal nimmt ihn wieder weg; mit dem nächsten Zug oder der nächsten Berührung des Bretts ist alles wieder sauber.",
            )
            Bullet(
                "Zeichenmodus",
                "dreimal schnell aufs Brett tippen" + (if (touch) "" else " oder ${settings.shortcutLabel(Command.DRAW)}") + ". Ein grüner Rahmen zeigt ihn an: " +
                    "Antippen kreist ein Feld ein, Ziehen malt einen Pfeil, und Züge sind gesperrt. „Löschen“ wischt alles weg, " +
                    "„Fertig“ oder nochmal dreimal tippen beendet ihn.",
            )
            Bullet(
                "Farben und Felder",
                "beim Zeichnen liegt unten auf dem Brett eine Leiste: sechs Stifte, dazu Kreis oder ausgefülltes Feld " +
                    "für das, was ein Tipp auf ein Feld malt. Die Wahl gilt für alles Zeichnen, bis du sie änderst. " +
                    "Dasselbe mit einem anderen Stift färbt um." +
                    (if (touch) "" else " Am Computer: Shift malt mit Stift 2, Alt mit 3, beide mit 4.") +
                    " Welche Farbe jeder Stift hat, stellst du " + (if (touch) "" else "mit ${settings.shortcutLabel(Command.COLORS)} oder ") +
                    "in der Konfiguration unter „Brett“ ein: aus 16 Farben oder als eigenen Code mit Namen, z. B. #7FFFD4 „Aquamarin“.",
            )
            if (!touch) {
                SubHeading("Tasten beim Zeichnen")
                Para(
                    "Solange gezeichnet wird (Zeichenmodus, eine Zeichnung zum Abfragen oder aus dem Gedächtnis), haben einzelne Tasten " +
                        "eine eigene Bedeutung – ohne ${settings.prefixLabel}. Steht der Cursor in einem Textfeld, landen Buchstaben dort; " +
                        "ein Tipp aufs Brett holt die Tasten zurück.",
                )
                for (draw in DrawKey.entries) ShortcutRow(settings.drawKeyOf(draw).toString(), draw.label, null)
                ShortcutRow("Esc", "Zeichnen beenden", null)
                ShortcutRow("← →  /  ↑ ↓", "Stift wechseln  /  Kreis oder Feld", null)
                Para("Belegen lassen sie sich in der Konfiguration unter „Tastenkürzel“.")
            }
            Para("So Gezeichnetes ist nur für dich, für den Moment: es wird nicht gespeichert und nie abgefragt. Das gilt im Editor wie beim Üben.")
            Bullet(
                "Wegwischen",
                (if (touch) "das Kürzel „Wegwischen“" else settings.shortcutLabel(Command.CLEAR)) +
                    " nimmt sofort alles Gezeichnete vom Brett, wie „Löschen“ in der Leiste. Gespeicherte Zeichnungen, die nur angezeigt werden, bleiben.",
            )
            if (!touch) {
                Bullet(
                    "Ausblenden",
                    "Shift+A (ohne ${settings.prefixLabel}, nicht in einem Textfeld) zeigt das Brett ohne alles Gezeichnete, " +
                        "auch ohne die Zeichnungen zum Abfragen; nochmal Shift+A zeigt es wieder. " +
                        "Weg ist dabei nichts. Sobald du zeichnest, ist alles wieder zu sehen.",
                )
            }
            SubHeading("Zeichnungen zum Abfragen")
            Para(
                "Im Editor (Durchgehen oder Bearbeiten) legt „+ Zeichnung hier“" + (if (touch) "" else " oder ${settings.shortcutLabel(Command.DRAW_KEPT)}") +
                    " eine Zeichnung an, die mit der Variante gespeichert wird. " +
                    "Der Rahmen wird blau: Antippen kreist ein Feld ein, Ziehen malt einen Pfeil, dasselbe nochmal nimmt es weg. " +
                    "Dazu kannst du eine Frage oder einen Namen eintragen („Wo sind die schwachen Felder?“).",
            )
            Para("Beim Durchgehen und Abspielen siehst du sie blau an ihrer Stellung. Ein Tipp auf eine Zeichnung in der Liste springt dorthin und bearbeitet sie.")
            Para(
                "Nach dem Puzzle (und nach den Theorie-Lücken) wird jede Zeichnung abgefragt: das Brett zeigt ihre Stellung, du zeichnest aus dem Gedächtnis, " +
                    "„Prüfen“ vergleicht. Grün war richtig, orange fehlte, rot war zu viel; jeder Fehler zählt wie ein falscher Zug. " +
                    "Der Stift zählt mit. "  +
                    "Ein Pfeil zählt nur in seiner Richtung. „Züge üben“ fragt keine Zeichnungen ab.",
            )
            Para("Ändern sich die Züge vor einer Zeichnung, passt sie nicht mehr zur Stellung und fällt weg.")
        }
        HelpTopic.PLAYER -> {
            Para("Wer sich eine Stellung oder Zugfolge nicht mehr merkt, lässt die Variante einfach ablaufen, statt jeden Zug anzuklicken.")
            Bullet("▶ Abspielen", "auf der Startseite bei einer Variante, oder im Editor direkt unter dem Brett. Es beginnt am Start (oder am Ende erneut von vorn) und geht von allein Zug um Zug weiter.")
            Bullet("⏸ Pause", "hält an der aktuellen Stellung an. Auch jeder Klick auf ein Feld, einen Pfeil oder einen Zug in der Liste hält den Player an.")
            Bullet("− / +", "weniger oder mehr Zeit pro Zug, gerade ${formatSeconds(settings.playDelayMs.toLong())} (zwischen ${formatSeconds(PLAY_DELAY_MIN.toLong())} und ${formatSeconds(PLAY_DELAY_MAX.toLong())}).")
            Bullet("Wiederholen", "beginnt nach dem letzten Zug wieder von vorn, bis du pausierst.")
            Para(
                "Als Kürzel: " + (if (touch) "ein Bereich beim Doppeltippen lässt sich auf „Abspielen“ legen." else "${settings.shortcutLabel(Command.PLAY)}.") +
                    " Das Gleiche stellst du auch in der Konfiguration ein.",
            )
            ConfigButton(vm, "Tempo einstellen")
        }
        HelpTopic.PLAYLIST -> {
            Para("Eine Playlist sind Varianten, die nacheinander drankommen, ohne dass du jede einzeln anklickst. Jede Eröffnung auf der Startseite ist schon eine – mit all ihren Varianten in der Reihenfolge der Liste. Dazu kannst du dir eigene zusammenstellen.")
            Bullet("▶ Abspielen", "zeigt die Stellungen: die Varianten laufen nacheinander mit dem Player ab. Die Endstellung bleibt kurz stehen, dann beginnt die nächste. „← Vorherige“ und „Nächste →“ springen, ⏸ hält an. Mit „Wiederholen“ fängt sie nach der letzten Variante von vorn an.")
            Bullet("Lernen", "fragt die Varianten nacheinander als Puzzle ab. Erst wenn du eins ohne Fehler gelöst hast, geht es mit „Gut – nächstes Puzzle“ weiter; mit Fehler kommt dasselbe Puzzle sofort nochmal. Oben steht, wo du bist („Puzzle 2 von 5“).")
            Para("Lernen mit Spaced Repetition bleibt davon unberührt: Playlists zählen nicht als Wiederholung.")
            SubHeading("Eigene Playlists")
            Bullet("+ Neue Playlist", "unter „Meine Playlists“ ganz unten auf der Startseite, unter dem Archiv: Varianten antippen – aus beliebigen Eröffnungen –, dann „Als Playlist speichern“ und einen Namen geben. „Öffnen“ zeigt die Playlists mit ihren Knöpfen." + if (touch) " Auf dem Handy startet ein Widget eine Playlist mit einem Tipp." else "")
            Bullet("Reihenfolge", "zeigt die Varianten der Playlist; ↑ und ↓ verschieben eine, ✕ nimmt sie heraus.")
            Bullet("Varianten ändern", "hakt die Varianten der Playlist an; weitere antippen oder abwählen, dann „Übernehmen“. Neue kommen ans Ende.")
            Bullet("Umbenennen, Löschen", "betreffen nur die Playlist, die Varianten bleiben.")
            SubHeading("Anpinnen")
            Bullet("Anpinnen", "holt eine Eröffnung ganz nach oben, über alle anderen. Bis zu ${Library.MAX_PINNED} Eröffnungen gehen; „Lösen“ stellt sie wieder an ihren Platz.")
            SubHeading("Auswählen und Löschen")
            Bullet("Auswählen", "bei einer Eröffnung zeigt an jeder Variante ein Kästchen; " + (if (touch) "antippen" else "anklicken") + " wählt sie aus. „Alle auswählen“ nimmt eine ganze Eröffnung dazu. Schneller: eine Variante lange drücken – das Auswählen beginnt mit ihr –, oder den Namen einer Eröffnung für alle ihre Varianten. Oben steht dann, was mit der Auswahl geht: als Playlist speichern, abspielen, lernen, archivieren oder löschen. „Fertig“ beendet das Auswählen.")
            Bullet("Löschen", "bei einer Eröffnung löscht sie mit allen Varianten. Wie beim Löschen einer Variante fragt die App erst nach, und der Lernstand ist danach weg.")
            SubHeading("Suchen")
            Para("Das Suchfeld unter den Zahlen auf der Startseite zeigt nur die Varianten, auf die alle Begriffe passen – auch im Archiv. Die Treffer lassen sich gleich abspielen, lernen oder auswählen.")
            Bullet("Züge", "gelten ab dem Anfang: „d4“ findet die 1.d4-Eröffnungen (nicht jeden Sizilianer, in dem später d4 kommt), „e4 c5“ findet 1.e4 c5, ein Schwarzzug allein die erste Antwort („c5“ ist 1…c5).")
            Bullet("Mit Zugnummer", "gilt ein Zug genau dort: „6.f3“, „3...e6“ oder „3. d4“. Deutsche Figuren gehen auch (Sf3 = Nf3), x, + und = darf man weglassen.")
            Bullet("Farbe", "„weiß“ oder „schwarz“: die Seite, die du in der Variante spielst.")
            Bullet("Alles andere", "wird im Namen der Eröffnung und der Variante gesucht, z. B. „najdorf“. Mehrere Begriffe: „schwarz c5 najdorf“. ✕ oder Esc leert das Feld.")
            Bullet(if (touch) "Ein- und ausblenden" else settings.shortcutLabel(Command.SEARCH), "blendet das Suchfeld aus – die Suche ist dann weg – und wieder ein, mit dem Cursor darin." + if (touch) " Steht in der Kürzel-Liste am Pferd unter „Suchen“." else "")
            Para("Solange gesucht wird, fehlen bei den Eröffnungen die Knöpfe für die ganze Eröffnung (Playlist, Archivieren, Löschen …), damit sie nicht die ausgeblendeten Varianten treffen. Im Archiv bleibt „Zurückholen“: es holt genau die angezeigten Varianten der Eröffnung zurück.")
            SubHeading("Archiv")
            Para("Zum Beiseitelegen statt Löschen, z. B. wenn du ein neues Repertoire aufbaust und das alte nicht im Weg sein soll.")
            Bullet("Archivieren", "bei einer Eröffnung, einer Variante oder einer Auswahl legt sie ins Archiv ganz unten auf der Startseite. Dort werden sie nicht abgefragt, zählen nicht bei „fällig“ und „neu“, fehlen in den Playlists, und ihre Züge gelten beim Üben nicht mehr als „andere Variante“. Eine angepinnte Eröffnung wird gelöst.")
            Bullet("Im Archiv", "„Öffnen“ zeigt alles darin. „Durchgehen“ öffnet eine Variante zum Anschauen, „Als Vorlage“ beginnt mit ihren Zügen eine neue Variante im Repertoire, „Zurückholen“ bringt sie mit ihrem alten Lernstand zurück, „Löschen“ löscht sie endgültig.")
        }
        HelpTopic.HORSE -> {
            Para("Unten rechts sitzt ein kleines Pferd. Es ersetzt am Handy die Tastenkürzel vom Computer.")
            Bullet("Antippen", "öffnet die Liste aller Kürzel; jeder Eintrag lässt sich dort auch direkt antippen.")
            Bullet("Halten", "wählt nach der Zeit. Der Ring ums Pferd füllt sich einmal pro Schritt, und daneben steht, was beim Loslassen passiert.")
            Bullet("Wegziehen", "den Finger vom Pferd wegziehen bricht ab.")
            SubHeading("Gerade eingestellt: ${formatSeconds(settings.holdStepMs.toLong())} pro Schritt")
            for (command in Command.entries.filter { (it.holdSteps ?: 0) > 0 }) {
                ShortcutRow(formatSeconds(command.holdSteps!!.toLong() * settings.holdStepMs) + " halten", command.label, null)
            }
            Spacer(Modifier.height(8.dp))
            Para("Zu schnell oder zu langsam? Die Haltezeit pro Schritt lässt sich zwischen ${formatSeconds(HOLD_STEP_MIN.toLong())} und ${formatSeconds(HOLD_STEP_MAX.toLong())} einstellen.")
            ConfigButton(vm, "Haltezeit einstellen")
        }
        HelpTopic.TAP_ZONES -> {
            Para(
                "Der Bildschirm ist in Bereiche geteilt, standardmäßig zwei Spalten und drei Reihen; wie viele es sein sollen, " +
                    "stellst du in der Konfiguration ein (1–$TAP_COLS_MAX Spalten, 1–$TAP_ROWS_MAX Reihen – zum Beispiel nur oben und unten). Zweimal schnell auf eine freie " +
                    "Stelle tippen führt aus, was diesem Bereich zugeordnet ist – auf jedem Bildschirm, auch mitten in einem Puzzle.",
            )
            Para(
                "Frei heißt: kein Knopf, kein Textfeld und nicht das Brett. Die funktionieren ganz normal weiter; " +
                    "auf dem Brett schaltet dreimal Tippen den Zeichenmodus um.",
            )
            SubHeading(if (settings.tapZonesOn) "Gerade eingestellt" else "Gerade ausgeschaltet – so wäre es eingestellt")
            ZoneGrid(settings, onPick = null)
            Spacer(Modifier.height(12.dp))
            ConfigButton(vm, "Bereiche einstellen")
        }
        HelpTopic.KEYBOARD -> {
            Para(
                "Erst ${settings.prefixLabel}, dann eine Taste – wie bei tmux. Geht überall, auch mitten in einem Puzzle: " +
                    "danach geht es dort weiter. Die Taste selbst landet nie in einem Textfeld.",
            )
            for (command in Command.entries) ShortcutRow(settings.shortcutLabel(command), command.label, null)
            SubHeading("Tasten ändern")
            Para(
                "Passt ein Buchstabe nicht, lässt er sich in der Konfiguration ändern: auf die Taste klicken, die neue drücken. " +
                    "Erlaubt sind Buchstaben, Ziffern und ?; ist die Taste schon vergeben, tauschen die beiden. " +
                    "Auch das B nach Strg lässt sich durch einen anderen Buchstaben ersetzen. " +
                    "Die Liste der Kürzel kommt immer auch mit ? oder h, falls man die eigene Belegung vergessen hat.",
            )
            Para(
                "${settings.prefixLabel} ist der Navigator zwischen den Modi: ein Buchstabe, der noch keinen Befehl hat, " +
                    "öffnet die Konfiguration bei den Tastenkürzeln, wo du ihn belegen kannst. " +
                    "Die oft gebrauchten Befehle liegen in der unteren Reihe (y x c v b n m), nah an Strg und B. " +
                    "Strg darf gedrückt bleiben: ${settings.prefixLabel} Strg+V ist dasselbe wie ${settings.prefixLabel} v, " +
                    "zweimal ${settings.prefixLabel} also ${settings.prefixLabel} ${settings.prefixKey}.",
            )
            ConfigButton(vm, "Tasten ändern")
            SubHeading("Weitere Tasten")
            for ((keys, label) in OTHER_KEYS) ShortcutRow(keys, label, null)
        }
        HelpTopic.LICHESS -> {
            val db = if (touch) "das Kürzel „Datenbank“" else settings.shortcutLabel(Command.EXPLORER)
            val notes = if (touch) "das Kürzel „Notizen“" else settings.shortcutLabel(Command.NOTES)
            SubHeading("Eröffnungsdatenbank")
            Para(
                "$db öffnet neben dem Brett lichess' Eröffnungsdatenbank für die Stellung, die gerade auf dem Brett steht: " +
                    "jeder Zug, der dort gespielt wurde, wie oft, und wie die Partien ausgingen (weiß · remis · schwarz). " +
                    "„Meister“ sind Partien starker Spieler über dem Brett, „lichess“ Online-Partien ab 1600 (Blitz und langsamer). " +
                    "Das Fenster geht mit dem Brett mit, ein Klick auf einen Zug spielt ihn im Editor. Nochmal $db schließt es.",
            )
            Para(
                "lichess gibt die Datenbank nur mit einem persönlichen API-Schlüssel heraus: auf ${Explorer.TOKEN_PAGE} einen neuen anlegen " +
                    "(kein Häkchen nötig) und in der Konfiguration unter „lichess“ einfügen. Jeder nimmt seinen eigenen; er bleibt auf dem Gerät.",
            )
            ConfigButton(vm, "Schlüssel eintragen")
            SubHeading("Eigene Partien (wie openingtree)")
            Para(
                "Der dritte Reiter „Partien“ zeigt statt der Datenbank die Partien eines Spielers als Baum, wie openingtree.com: " +
                    "welche Züge er in jeder Stellung gespielt hat, wie oft, wie die Partien ausgingen, dazu die Partien, die herausstechen " +
                    "(zuletzt gespielt, bester Sieg, schlimmste Niederlage – ein Klick öffnet sie). Die Partien kommen von lichess oder " +
                    "chess.com (Kontoname, Farbe, Tempo, wie viele; beide geben sie ohne Anmeldung heraus) oder aus einer PGN-Datei. " +
                    "In den Baum kommen die ersten ${GameTree.MAX_PLIES / 2} Züge jeder Partie; er bleibt gespeichert, bis du andere Partien lädst.",
            )
            Para(
                "„Als .tree speichern“ schreibt den Baum so, dass openingtree.com ihn mit „Load tree“ öffnet, und „openingtree-Datei öffnen“ " +
                    "liest einen dort gespeicherten Baum. Ein Klick auf einen Zug spielt ihn im Editor, wie bei der Datenbank.",
            )
            SubHeading("Engine")
            val engineCmd = if (touch) "das Kürzel „Engine“" else settings.shortcutLabel(Command.ENGINE)
            Para(
                "$engineCmd lässt eine Engine die Stellung auf dem Brett rechnen: die besten Linien mit Bewertung aus Sicht von Weiß " +
                    "(+0,31 heißt Weiß steht etwas besser, #3 Matt in drei), immer tiefer, bis sich die Stellung ändert. " +
                    "Ein Tipp/Klick auf eine Linie spielt ihren ersten Zug im Editor, " +
                    (if (touch) "langes Drücken" else "Shift+Klick") + " die ganze Linie.",
            )
            Para(
                (if (touch) "Im Editor („♞ Gegen Engine“ oder im Engine-Fenster „Gegner“)" else "${settings.opponentLabel}") +
                    " wird die Engine zum Gegner: wähle, welche Seite sie spielt und wie tief sie rechnet. " +
                    "Ab dann zieht sie für ihre Seite, sobald sie am Ende der Variante am Zug ist, und du spielst die andere Farbe.",
            )
            Para(
                if (touch) {
                    "Am Handy läuft die Engine nicht lokal, sondern über SSH auf deinem Mac oder Linux-PC im selben WLAN. Dort einmal SSH " +
                        "einschalten (Mac: Systemeinstellungen → Allgemein → Teilen → „Entfernte Anmeldung“; Linux: " +
                        "„sudo systemctl enable --now sshd“), dann unter Konfiguration → Engines → Geräte über SSH koppeln die IP oder den " +
                        "Namen, Benutzername und Passwort eintragen und „Koppeln & suchen“ tippen. Das Passwort braucht FireHorse nur " +
                        "einmal, danach meldet es sich mit einem eigenen Schlüssel an. Gefundene Engines wie Stockfish mit „Hinzufügen“ " +
                        "übernehmen. Geht die App in den Hintergrund, hört die Engine am Computer auf; kommst du zurück, verbindet " +
                        "FireHorse von selbst neu."
                } else {
                    "FireHorse lädt keine Engine herunter. Unter Konfiguration → Engines gibst du den Pfad zu einer lokalen UCI-Engine an " +
                        "(oder legst sie in ${vm.engineFolder}) oder koppelst einen anderen Computer über SSH."
                },
            )
            SubHeading("Eröffnungsnotizen")
            Para(
                "$notes öffnet deine Notizen zur Eröffnung, die gerade offen ist – Pläne, typische Fallen, was für die ganze Eröffnung gilt. " +
                    "Oben wechselst du zu einer anderen Eröffnung oder zu „Allgemein“ für alles, was zu keiner bestimmten gehört. " +
                    "Gespeichert wird beim Wechseln und beim Schließen.",
            )
        }
        HelpTopic.MCP -> {
            Para(
                "FireHorse lässt sich als MCP-Server („--mcp“) direkt von einem KI-Assistenten steuern. " +
                    "So kannst du in natürlicher Sprache ganze Repertoires aus lichess-Häufigkeiten und Engine-Zügen aufbauen lassen.",
            )
            SubHeading("Einrichten")
            Para(
                "Trage in deinem MCP-Client (Claude Desktop, Claude Code, Antigravity, Cursor) den Befehl „${mcpExecutableHint().ifBlank { "/opt/firehorse/bin/FireHorse" }}“ " +
                    "mit dem Argument „--mcp“ ein. Den fertigen JSON-Block findest du in der Konfiguration unter „MCP (KI-Steuerung)“.",
            )
            ConfigButton(vm, "Zur MCP-Konfiguration")
            SubHeading("Beispiel-Auftrag")
            Para(
                "„Schau dir im Elephant Gambit (1. e4 e5 2. Nf3 d5) für Schwarz die 10 häufigsten lichess-Züge an, " +
                    "nimm jede zweite gegnerische Abweichung mit 2 Zügen mit, lass Stockfish bis Zug 10 rechnen und " +
                    "speichere 30 Varianten als Variante 1, Variante 2, … unter Elephant Gambit.“",
            )
            SubHeading("Live-Reload & Google Colab (T4 GPU)")
            Para(
                "Wenn die Desktop-App offen ist, übernimmt sie neue Varianten vom MCP-Server automatisch nach ein bis zwei Sekunden. " +
                    "Für lange Läufe auf einer kostenlosen Google-Colab-T4-GPU liegt im Projekt unter tools/colab/ ein Notebook und " +
                    "ein Wrapper-Skript für Lc0 (Leela Chess Zero, CUDA-fp16).",
            )
        }
        HelpTopic.DATA -> {
            Para("Alles wird nach jeder Änderung und jeder Antwort sofort gespeichert, in: ${vm.dataLocation}")
            if (vm.canTransfer) {
                Bullet("Alle exportieren", "schreibt Varianten und Lernstand in eine .json-Datei, z. B. um sie vom Computer aufs Handy zu bringen. „Exportieren“ bei einer Eröffnung auf der Startseite nimmt nur diese.")
                Bullet(
                    "Importieren",
                    "holt eine solche Datei herein – auch direkt über „Eröffnungen einfügen“ auf der Startseite" +
                        (if (touch) "" else " oder per Drag & Drop einer .json-Datei ins Fenster") +
                        ". Danach fragt FireHorse: „Dazunehmen“ – neue Varianten kommen dazu, vorhandene werden aktualisiert, " +
                        "deine anderen bleiben. „Ersetzen“ – alle deine Varianten werden mit Lernstand gelöscht und nur die aus der Datei geladen.",
                )
            }
            if (touch) Para("Achtung: Deinstallieren löscht den App-Speicher und damit den Lernstand. Vorher exportieren.")
            ConfigButton(vm, "Zu Export und Import")
        }
    }
}

@Composable
private fun ConfigButton(vm: AppViewModel, text: String) {
    Spacer(Modifier.height(4.dp))
    OutlinedButton(onClick = vm::openConfig) { Text(text) }
}

@Composable
private fun Para(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(bottom = 10.dp))
}

@Composable
private fun Hint(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun SubHeading(text: String) {
    Text(text, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 8.dp, bottom = 6.dp))
}

/** "• **Title** – text" */
@Composable
private fun Bullet(title: String, text: String) {
    Row(Modifier.padding(bottom = 8.dp)) {
        Text("•  ", style = MaterialTheme.typography.bodyMedium)
        Text(
            buildAnnotatedString {
                withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(title) }
                append(" – ")
                append(text)
            },
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

/**
 * The six pens: pick one, then its color on the little board of inks, or type in any color as
 * "#7FFFD4" with a name. A board shows all six as arrows and fields, as they will look. The same
 * in the configuration and in its own window (Ctrl+B k).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PenColors(vm: AppViewModel) {
    val colors = vm.library.settings.penColors
    var chosen by remember { mutableStateOf(0) }
    Text(
        "Sechs Stifte zum Zeichnen; beim Zeichnen wechseln ← → (am Handy die Leiste unten auf dem Brett). " +
            "Tippe einen Stift an, dann seine Farbe – aus dem Farbbrett oder als Code wie #7FFFD4. Schon Gezeichnetes nimmt die neue Farbe an.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(Modifier.height(8.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        colors.forEachIndexed { i, color ->
            Box(
                Modifier.size(36.dp)
                    .border(3.dp, if (i == chosen) MaterialTheme.colorScheme.primary else Color.Transparent, RoundedCornerShape(8.dp))
                    .padding(4.dp)
                    .background(color.solid, RoundedCornerShape(5.dp))
                    .clickable { chosen = i },
                contentAlignment = Alignment.Center,
            ) {
                Text("${i + 1}", color = color.onTop, fontWeight = FontWeight.SemiBold)
            }
        }
    }
    Spacer(Modifier.height(4.dp))
    Text("Stift ${chosen + 1}: ${colors[chosen].label} (${colors[chosen].hex})", style = MaterialTheme.typography.bodyMedium)
    Spacer(Modifier.height(8.dp))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // The inks laid out like a little board, four by four.
        Column {
            for (row in Ink.entries.chunked(4)) {
                Row {
                    for (ink in row) {
                        val current = ink.pen == colors[chosen]
                        Box(
                            Modifier.size(40.dp).background(ink.pen.solid)
                                .border(if (current) 3.dp else 0.dp, if (current) Color.White else Color.Transparent)
                                .clickable { vm.setPenColor(chosen, ink.pen) },
                        )
                    }
                }
            }
        }
        ChessBoard(
            position = Position.START,
            whiteBottom = true,
            lastMove = null,
            marks = emptyMap(),
            interactive = false,
            onMove = {},
            modifier = Modifier.size(220.dp),
            kept = PEN_PREVIEW.map(::KeptMark),
        )
    }
    Spacer(Modifier.height(12.dp))
    HexColor(vm, chosen, colors[chosen])
    TextButton(onClick = vm::resetPens) { Text("Standardfarben") }
}

/** Any color for pen [index], typed in as a code like "#7FFFD4", with a name for the feedback. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HexColor(vm: AppViewModel, index: Int, current: PenColor) {
    // Starts with what the pen has, again whenever another pen is picked or the color changes.
    var code by remember(index, current) { mutableStateOf(current.hex) }
    var name by remember(index, current) { mutableStateOf(current.label) }
    val typed = PenColor.parse(code)
    Text("Eigene Farbe", style = MaterialTheme.typography.bodyMedium)
    Spacer(Modifier.height(4.dp))
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(40.dp).border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(6.dp))
                .padding(3.dp).background(typed?.solid ?: Color.Transparent, RoundedCornerShape(4.dp)),
        )
        OutlinedTextField(
            code, { code = it },
            label = { Text("Code") }, placeholder = { Text("#7FFFD4") },
            singleLine = true, isError = typed == null,
            modifier = Modifier.typing(vm).width(130.dp).onPreviewKeyEvent(vm.shortcutKeys::handle),
        )
        OutlinedTextField(
            name, { name = it },
            label = { Text("Name") }, placeholder = { Text("Aquamarin") },
            singleLine = true,
            modifier = Modifier.typing(vm).width(170.dp).onPreviewKeyEvent(vm.shortcutKeys::handle),
        )
        Button(onClick = { vm.setPenHex(index, code, name) }, enabled = typed != null) { Text("Für Stift ${index + 1}") }
    }
    if (typed == null) {
        Text(
            "Kein Farbcode – sechs Zeichen 0–9 und A–F, z. B. #7FFFD4 (Aquamarin) oder #FF1493 (Pink).",
            style = MaterialTheme.typography.bodySmall,
            color = Color(0xFFE57373),
        )
    }
}

/** The pen colors in a window over whatever is open: Ctrl+B k. */
@Composable
internal fun PenColorsDialog(vm: AppViewModel) {
    AlertDialog(
        onDismissRequest = { vm.colorsOpen = false },
        title = { Text("Zeichenfarben") },
        text = { Column(Modifier.verticalScroll(rememberScrollState())) { PenColors(vm) } },
        confirmButton = { Button(onClick = { vm.colorsOpen = false }) { Text("Fertig") } },
    )
}

/** One arrow and one field per pen, on the files a to f. */
private val PEN_PREVIEW: List<Mark> = (0 until Ink.PENS).flatMap { i ->
    val file = 'a' + i
    val field = parseSquare("${file}5")
    listOf(Mark(parseSquare("${file}2"), parseSquare("${file}4"), i), Mark(field, field, i, field = true))
}
