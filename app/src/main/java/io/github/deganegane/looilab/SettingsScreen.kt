package io.github.deganegane.looilab

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Star
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.List
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Face
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Settings, the way Ergbeat does them: a short overview whose rows say what is set now, and one
 * page per group behind each row. Back on a page returns to the overview.
 */
private enum class Page(val title: String) {
    CHARACTER("Osobnost"), LOOK("Izgled lica"), VOICE("Glas i jezik"), MEMORY("Pamćenje"),
    ROBOT("Robot"), CAMERA("Kamera i zaslon"), GEMINI("Mozak"),
}

class SettingsActions(
    val onBack: () -> Unit,
    val onConnect: () -> Unit,
    val onApply: () -> Unit,
    val onPhoto: () -> Unit,
    val onDiagnostics: () -> Unit,
    val onLight: (String) -> Unit,
    val onExport: () -> Unit,
    val onImport: () -> Unit,
    val onImportModel: () -> Unit,
)

@Composable
fun SettingsScreen(ble: LooiBle, brain: StevoBrain, memory: Memory, local: LocalBrain, face: FaceState, a: SettingsActions) {
    var page by rememberSaveable { mutableStateOf<Page?>(null) }
    BackHandler { if (page != null) page = null else a.onBack() }
    val hubScroll = rememberScrollState()
    AnimatedContent(
        targetState = page,
        transitionSpec = {
            val forward = targetState != null
            (slideInHorizontally(tween(260)) { w -> if (forward) w / 5 else -w / 5 } + fadeIn(tween(260))) togetherWith
                (slideOutHorizontally(tween(260)) { w -> if (forward) -w / 5 else w / 5 } + fadeOut(tween(180)))
        },
        label = "settingsPage",
    ) { p ->
        if (p == null) Hub(ble, brain, memory, local, face, hubScroll, a, onOpen = { page = it })
        else SettingsPage(p.title, onBack = { page = null }) {
            when (p) {
                Page.CHARACTER -> CharacterPage(brain, face)
                Page.LOOK -> LookPage(brain, face)
                Page.VOICE -> VoicePage(brain)
                Page.MEMORY -> MemoryPage(memory, a)
                Page.ROBOT -> RobotPage(ble, brain, a)
                Page.CAMERA -> CameraPage(brain, a)
                Page.GEMINI -> GeminiPage(brain, local, a)
            }
        }
    }
}

// ---- overview ----------------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TopBar(title: String, onBack: () -> Unit) {
    TopAppBar(
        title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Natrag") } },
        colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
    )
}

@Composable
private fun Hub(ble: LooiBle, brain: StevoBrain, memory: Memory, local: LocalBrain, face: FaceState, scroll: ScrollState, a: SettingsActions, onOpen: (Page) -> Unit) {
    val robot by ble.state.collectAsState()
    val notes by memory.notes.collectAsState()
    Scaffold(topBar = { TopBar("Postavke", a.onBack) }) { padding ->
      Box(Modifier.fillMaxSize().padding(padding).background(MaterialTheme.colorScheme.background), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier.widthIn(max = 720.dp).fillMaxWidth()
                .verticalScroll(scroll).padding(horizontal = 16.dp, vertical = 8.dp)
        ) {
            HubGroup(brain.name) {
                HubRow(Icons.Rounded.Person, "Osobnost", brain.name + " · " + listOf("miran", "normalan", "živahan")[brain.liveliness.coerceIn(0, 2)] + " · " + brain.personality.take(50)) { onOpen(Page.CHARACTER) }
                HubRow(Icons.Rounded.Star, "Izgled lica", face.theme.label + " · " + face.theme.about) { onOpen(Page.LOOK) }
                HubRow(Icons.Rounded.Call, "Glas i jezik",
                    listOf(StevoBrain.LANGUAGES[brain.language] ?: "", brain.voice,
                        "%.2f×".format(brain.speed), "visina %.2f×".format(brain.pitch)).joinToString(" · ")) { onOpen(Page.VOICE) }
                HubRow(Icons.AutoMirrored.Rounded.List, "Pamćenje",
                    Memory.LEVELS[memory.level] + " · " + notes.size + " bilješki · " + (Memory.KEEP[memory.keepDays] ?: "")) { onOpen(Page.MEMORY) }
            }
            HubGroup("Robot") {
                HubRow(Icons.Rounded.Build, "Robot",
                    (if (robot == ConnState.READY) "Spojen" else if (robot == ConnState.SCANNING || robot == ConnState.CONNECTING) "Tražim…" else "Nije spojen") +
                        " · svjetlo: " + (LIGHT_MODES.firstOrNull { it.first == brain.lightMode }?.second ?: "")) { onOpen(Page.ROBOT) }
                HubRow(Icons.Rounded.Face, "Kamera i zaslon",
                    listOf(if (brain.tracking) "Praćenje lica" else "Bez praćenja", if (brain.vision) "vidi" else "ne vidi",
                        if (brain.keepScreenOn) "ekran upaljen" else "ekran se gasi").joinToString(" · ")) { onOpen(Page.CAMERA) }
            }
            HubGroup("Aplikacija") {
                HubRow(Icons.Rounded.Lock, "Mozak",
                    (BRAIN_MODES.firstOrNull { it.first == brain.brainMode }?.second ?: "") +
                        (if (brain.apiKey.isBlank()) " · nema Gemini ključa" else "") +
                        (if (brain.groqKey.isNotBlank()) " · Groq ključ" else "") +
                        if (local.ready) " · model na mobitelu spreman" else " · model na mobitelu nije spreman") { onOpen(Page.GEMINI) }
                HubRow(Icons.Rounded.Info, "Dijagnostika", "Ručna vožnja, animacije, dnevnik Bluetootha") { a.onDiagnostics() }
            }
            Text(
                "Stevo ${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp),
            )
        }
      }
    }
}

@Composable
private fun HubGroup(label: String, content: @Composable ColumnScope.() -> Unit) {
    Text(
        label.uppercase(), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 4.dp, top = 18.dp, bottom = 8.dp),
    )
    Column(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium).background(MaterialTheme.colorScheme.surfaceContainer), content = content)
}

@Composable
private fun HubRow(icon: ImageVector, title: String, summary: String, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(36.dp).clip(RoundedCornerShape(11.dp)).background(cs.surfaceContainerHighest), contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription = null, tint = cs.primary, modifier = Modifier.size(20.dp))
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(summary, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = cs.onSurfaceVariant)
    }
}

// ---- pages and their parts ------------------------------------------------------------------------

@Composable
private fun SettingsPage(title: String, onBack: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Scaffold(topBar = { TopBar(title, onBack) }) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).background(MaterialTheme.colorScheme.background)
                .verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
            content = content,
        )
    }
}

@Composable
private fun AppCard(content: @Composable ColumnScope.() -> Unit) {
    Card(
        Modifier.widthIn(max = 720.dp).fillMaxWidth(), shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) { Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp), content = content) }
}

@Composable
private fun CardTitle(text: String) = Text(text, style = MaterialTheme.typography.titleMedium)

@Composable
private fun Hint(text: String) =
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun SwitchRow(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (subtitle.isNotEmpty()) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

/** One choice out of a few, as segmented buttons (labels short enough to fit). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun <T> Segments(options: List<Pair<T, String>>, selected: T, onSelect: (T) -> Unit) {
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        options.forEachIndexed { i, (value, label) ->
            SegmentedButton(
                selected = value == selected, onClick = { onSelect(value) },
                shape = SegmentedButtonDefaults.itemShape(i, options.size),
            ) { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelMedium) }
        }
    }
}

@Composable
private fun SliderRow(label: String, value: Float, range: ClosedFloatingPointRange<Float>, onChange: (Float) -> Unit, onDone: () -> Unit) {
    Column {
        Row {
            Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
            Text("%.2f×".format(value), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.primary)
        }
        Slider(value = value, onValueChange = onChange, valueRange = range, onValueChangeFinished = onDone)
    }
}

// ---- pages ----------------------------------------------------------------------------------------

/** Every face as a live preview; a tap picks it. */
@Composable
private fun LookPage(brain: StevoBrain, face: FaceState) {
    FaceTheme.entries.forEach { t ->
        val preview = remember(t) { FaceState().apply { theme = t } }
        preview.name = face.name
        val chosen = face.theme == t
        Card(
            onClick = { face.theme = t; brain.faceTheme = t.name; preview.flash(Expr.HAPPY) },
            modifier = Modifier.widthIn(max = 720.dp).fillMaxWidth(), shape = MaterialTheme.shapes.medium,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            border = if (chosen) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
        ) {
            Box(Modifier.fillMaxWidth().aspectRatio(2.4f)) { StevoFace(preview, Modifier.fillMaxSize()) }
            Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(t.label, style = MaterialTheme.typography.titleMedium)
                    Text(t.about, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (chosen) Icon(Icons.Rounded.Check, contentDescription = "Odabrano", tint = MaterialTheme.colorScheme.primary)
            }
        }
    }
}

@Composable
private fun CharacterPage(brain: StevoBrain, face: FaceState) {
    var name by remember { mutableStateOf(brain.name) }
    var personality by remember { mutableStateOf(brain.personality) }
    AppCard {
        CardTitle("Ime")
        OutlinedTextField(name, { name = it; brain.name = it; face.name = brain.name }, singleLine = true, modifier = Modifier.fillMaxWidth())
        Hint("Ovako se predstavlja i na ovo ime se javlja.")
    }
    AppCard {
        CardTitle("Kakav je")
        OutlinedTextField(personality, { personality = it; brain.personality = it }, minLines = 4, modifier = Modifier.fillMaxWidth())
        Hint("Opiši ga svojim riječima, može i na hrvatskom: \"Govori kao stari radijski spiker\", \"Šapuće i sve mu je tajna\", \"Pomalo je mrzovoljan prije kave\". Vrijedi od idućeg razgovora.")
        TextButton(onClick = { personality = StevoBrain.DEFAULT_PERSONALITY; brain.personality = personality }) { Text("Vrati zadano") }
    }
    var swearing by remember { mutableStateOf(brain.swearing) }
    var lively by remember { mutableIntStateOf(brain.liveliness) }
    AppCard {
        CardTitle("Koliko se miče")
        Segments(listOf(0 to "Mirno", 1 to "Normalno", 2 to "Živahno"), lively) { lively = it; brain.liveliness = it }
        Hint(
            when (lively) {
                0 -> "Miče se samo kad sam odluči ili kad ga zamoliš."
                1 -> "Tijelo prati izraze lica, a dok priča ponekad kimne ili se okrene."
                else -> "Stalno je u pokretu: prati izraze, kima i vrti se dok priča, pleše kad je oduševljen."
            }
        )
    }
    var auto by remember { mutableIntStateOf(brain.autonomy) }
    AppCard {
        CardTitle("Kad je sam")
        Segments(listOf(0 to "Miruje", 1 to "Na mjestu", 2 to "Istražuje"), auto) { auto = it; brain.autonomy = it }
        Hint(
            when (auto) {
                0 -> "Ne miče se dok mu se ne obratiš."
                1 -> "Gleda okolo, proteže se, uzdahne od dosade, pozdravi te kad te vidi. Ne vozi."
                else -> "Uz to i prošeta po stolu u kratkim koracima. Staje na rubu (senzori poda) i vraća se, ali prvi put budi uz njega."
            }
        )
    }
    AppCard {
        SwitchRow("Smije psovati", "Prost i bezobrazan humor kao među prijateljima. Bez uvreda koje stvarno vrijeđaju.", swearing) {
            swearing = it; brain.swearing = it
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VoicePage(brain: StevoBrain) {
    var lang by remember { mutableStateOf(brain.language) }
    var voice by remember { mutableStateOf(brain.voice) }
    var speed by remember { mutableFloatStateOf(brain.speed) }
    var pitch by remember { mutableFloatStateOf(brain.pitch) }
    var interrupt by remember { mutableStateOf(brain.allowInterrupt) }
    AppCard {
        CardTitle("Jezik")
        Segments(StevoBrain.LANGUAGES.map { it.key to if (it.key == "auto") "Auto" else it.value }, lang) { lang = it; brain.language = it }
        Hint(if (lang == "auto") "Odgovara na jeziku na kojem mu se obratiš." else "Uvijek priča ${StevoBrain.LANGUAGES[lang]?.lowercase()}, dok ga ne zamoliš drugačije.")
    }
    AppCard {
        CardTitle("Glas")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StevoBrain.VOICES.forEach { v -> FilterChip(voice == v, { voice = v; brain.voice = v }, { Text(v) }) }
        }
        Spacer(Modifier.height(4.dp))
        SliderRow("Brzina", speed, 0.7f..1.6f, { speed = it }) { brain.speed = speed }
        SliderRow("Visina", pitch, 0.6f..1.8f, { pitch = it }) { brain.pitch = pitch }
        Hint("Brzina i visina se mijenjaju odmah, i usred razgovora.")
        TextButton(onClick = { speed = 1f; pitch = 1f; brain.speed = 1f; brain.pitch = 1f }) { Text("Vrati na 1×") }
    }
    AppCard {
        SwitchRow("Mogu ga prekinuti", "Mikrofon ostaje otvoren dok on priča. Isključi ako sam sebe čuje (jeka).", interrupt) {
            interrupt = it; brain.allowInterrupt = it
        }
    }
}

private val LIGHT_MODES = listOf("off" to "Ugašeno", "on" to "Upaljeno", "auto" to "Automatski")

private val dateFmt = SimpleDateFormat("d.M.yyyy. HH:mm", Locale.ROOT)

@Composable
private fun MemoryPage(memory: Memory, a: SettingsActions) {
    var level by remember { mutableIntStateOf(memory.level) }
    var keep by remember { mutableIntStateOf(memory.keepDays) }
    var confirm by remember { mutableStateOf(false) }
    val notes by memory.notes.collectAsState()
    val summaries by memory.summaries.collectAsState()
    val conversations by memory.conversations.collectAsState()
    AppCard {
        CardTitle("Koliko pamti")
        Segments(listOf(0 to "Ništa", 1 to "Bilješke", 2 to "+ Sažeci", 3 to "Sve"), level) { level = it; memory.level = it }
        Hint(
            when (level) {
                0 -> "Svaki razgovor kreće od nule."
                1 -> "Pamti važne činjenice o tebi (ime, obitelj, planove) iz razgovora u razgovor."
                2 -> "Činjenice i kratki sažetak svakog razgovora: zna o čemu ste pričali."
                else -> "Činjenice, sažeci i svi razgovori u arhivi, koju pretražuje kad spomeneš nešto od prije."
            }
        )
        Spacer(Modifier.height(4.dp))
        CardTitle("Čuvaj razgovore")
        Segments(Memory.KEEP.map { it.key to it.value }, keep) { keep = it; memory.keepDays = it }
        Hint("Bilješke ostaju dok ih ne obrišeš. Sve je spremljeno samo na ovom mobitelu.")
    }
    AppCard {
        CardTitle("Što zna o tebi (${notes.size})")
        if (notes.isEmpty()) Hint("Još ništa. Reci mu nešto o sebi.")
        notes.reversed().forEachIndexed { i, n ->
            if (i > 0) HorizontalDivider()
            Entry(n.text, dateFmt.format(Date(n.at))) { memory.deleteNote(n) }
        }
    }
    AppCard {
        CardTitle("Razgovori (${summaries.size})")
        if (summaries.isEmpty()) Hint("Sažetak nastaje nakon svakog razgovora.")
        summaries.reversed().take(30).forEachIndexed { i, s ->
            if (i > 0) HorizontalDivider()
            Entry(s.text, dateFmt.format(Date(s.at))) { memory.deleteSummary(s) }
        }
    }
    AppCard {
        CardTitle("Arhiva")
        Hint("$conversations spremljenih razgovora.")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = a.onExport) { Text("Izvoz") }
            OutlinedButton(onClick = a.onImport) { Text("Uvoz") }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { confirm = true }) { Text("Zaboravi sve", color = MaterialTheme.colorScheme.error) }
        }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("Zaboraviti sve?") },
        text = { Text("Brišu se sve bilješke, sažeci i razgovori. Ne može se vratiti, osim iz izvoza.") },
        confirmButton = { TextButton(onClick = { memory.forgetEverything(); confirm = false }) { Text("Zaboravi") } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("Odustani") } },
    )
}

@Composable
private fun Entry(text: String, date: String, onDelete: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(text, style = MaterialTheme.typography.bodyMedium)
            Text(date, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        IconButton(onClick = onDelete) { Icon(Icons.Rounded.Close, contentDescription = "Obriši", tint = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

@Composable
private fun RobotPage(ble: LooiBle, brain: StevoBrain, a: SettingsActions) {
    val robot by ble.state.collectAsState()
    var light by remember { mutableStateOf(brain.lightMode) }
    AppCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                CardTitle(if (robot == ConnState.READY) ble.deviceName ?: "LOOI" else "Robot")
                Hint(when (robot) {
                    ConnState.READY -> "Spojen"
                    ConnState.SCANNING -> "Tražim…"
                    ConnState.CONNECTING -> "Spajam…"
                    else -> "Nije spojen. Službena LOOI aplikacija mora biti zatvorena."
                })
            }
            if (robot == ConnState.READY) OutlinedButton(onClick = { ble.disconnect() }) { Text("Odspoji") }
            else FilledTonalButton(onClick = a.onConnect) { Text("Spoji") }
        }
    }
    AppCard {
        CardTitle("Svjetlo")
        Segments(LIGHT_MODES, light) { light = it; brain.lightMode = it; a.onLight(it) }
        Hint(
            when (light) {
                "auto" -> "Upali ga kad kamera vidi mrak (treba praćenje lica ili \"Stevo vidi\"), ugasi kad je svijetlo ili kad spava."
                "on" -> "Svjetlo stalno svijetli."
                else -> "Svjetlo je ugašeno. Stevo ga i dalje može upaliti ako ga zamoliš."
            }
        )
    }
}

@Composable
private fun CameraPage(brain: StevoBrain, a: SettingsActions) {
    var tracking by remember { mutableStateOf(brain.tracking) }
    var mirror by remember { mutableStateOf(brain.mirror) }
    var vision by remember { mutableStateOf(brain.vision) }
    var screen by remember { mutableStateOf(brain.keepScreenOn) }
    AppCard {
        SwitchRow("Praćenje lica", "Okreće se i gleda prema tebi. Radi na mobitelu, bez interneta.", tracking) { tracking = it; brain.tracking = it; a.onApply() }
        HorizontalDivider()
        SwitchRow("Zrcali smjer", "Uključi ako se okreće od tebe umjesto prema tebi.", mirror) { mirror = it; brain.mirror = it }
        HorizontalDivider()
        SwitchRow("Stevo vidi", "U razgovoru dobiva sličicu s kamere svakih 1,5 s, pa komentira i sam slika lijepe stvari. Troši više.", vision) {
            vision = it; brain.vision = it; a.onApply()
        }
    }
    AppCard {
        SwitchRow("Ekran uvijek upaljen", "Ekran se ne gasi ni izvan lica.", screen) { screen = it; brain.keepScreenOn = it; a.onApply() }
    }
    AppCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                CardTitle("Fotografije")
                Hint("Spremaju se u galeriju, mapa Pictures/Stevo.")
            }
            FilledTonalButton(onClick = a.onPhoto) { Text("Slikaj") }
        }
    }
}

/** The model the EVO Chat server runs; picking another one loads it there. */
@Composable
private fun ChatModelPicker(info: LocalBrain.EvoState, onPick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth()) {
        OutlinedTextField(
            info.currentName, {}, readOnly = true, singleLine = true, label = { Text("Model") },
            trailingIcon = { Icon(Icons.Rounded.ArrowDropDown, contentDescription = null) },
            modifier = Modifier.fillMaxWidth(),
        )
        Box(Modifier.matchParentSize().clickable { open = true })
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            info.models.forEach { m ->
                DropdownMenuItem(
                    text = { Text(m.name) },
                    onClick = { open = false; if (m.id != info.current) onPick(m.id) },
                    trailingIcon = if (m.id == info.current) ({ Icon(Icons.Rounded.Check, contentDescription = null) }) else null,
                )
            }
        }
    }
}

/** A model chosen from the list on the EVO-X2; typed by hand while the list is not there. */
@Composable
private fun ModelPicker(label: String, value: String, options: List<String>?, onPick: (String) -> Unit) {
    if (options.isNullOrEmpty()) {
        OutlinedTextField(value, onPick, singleLine = true, label = { Text(label) }, modifier = Modifier.fillMaxWidth())
        return
    }
    var open by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth()) {
        OutlinedTextField(
            value, {}, readOnly = true, singleLine = true, label = { Text(label) },
            trailingIcon = { Icon(Icons.Rounded.ArrowDropDown, contentDescription = null) },
            modifier = Modifier.fillMaxWidth(),
        )
        // The text field swallows taps, so a see-through layer on top opens the list.
        Box(Modifier.matchParentSize().clickable { open = true })
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { m ->
                DropdownMenuItem(
                    text = { Text(m + (MODEL_NOTES[m.substringBefore(':') + ":" + m.substringAfter(':', "latest")]?.let { "  ·  $it" } ?: "")) },
                    onClick = { onPick(m); open = false },
                    trailingIcon = if (m == value) ({ Icon(Icons.Rounded.Check, contentDescription = null) }) else null,
                )
            }
        }
    }
}

private val MODEL_NOTES = mapOf(
    "gemma4:e4b" to "najbrži",
    "gemma4:26b" to "brz, vidi slike",
    "qwen3.5:122b" to "najpametniji, vidi slike",
    "qwen3-coder-next:latest" to "za programiranje",
)

private val BRAIN_MODES = listOf("ollama" to "EVO-X2", "gemini" to "Gemini", "groq" to "Groq", "local" to "Mobitel", "auto" to "Auto")

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GeminiPage(brain: StevoBrain, local: LocalBrain, a: SettingsActions) {
    var key by remember { mutableStateOf(brain.apiKey) }
    var saved by remember { mutableStateOf(brain.apiKey.isNotBlank()) }
    var mode by remember { mutableStateOf(brain.brainMode) }
    val model by local.model.collectAsState()
    AppCard {
        CardTitle("Tko razmišlja")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            BRAIN_MODES.forEach { (value, label) ->
                FilterChip(selected = mode == value, onClick = { mode = value; brain.brainMode = value }, label = { Text(label) })
            }
        }
        Hint(
            when (mode) {
                "ollama" -> "Modeli na tvom EVO-X2: besplatno, bez kvote, dobar hrvatski. Kad EVO-X2 ne odgovara, prelazi na Groq ili model na mobitelu."
                "gemini" -> "Gemini Live: najprirodniji glas i najpametniji, ali treba internet i ima kvotu."
                "groq" -> "Veliki otvoreni model preko Groqa: besplatno, pametno, dobar hrvatski. Govori glasom mobitela."
                "local" -> "Model na samom mobitelu: besplatno i bez kvote. Sporiji, ravniji glas, manje pametan."
                else -> "Gemini dok radi; kad nema kvote, prelazi na EVO-X2, pa na Groq (ako ima ključ), a bez interneta na model na mobitelu."
            }
        )
    }
    var evoUrl by remember { mutableStateOf(brain.ollamaUrl) }
    var evoModel by remember { mutableStateOf(brain.ollamaModel) }
    var evoVision by remember { mutableStateOf(brain.ollamaVisionModel) }
    var evoState by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    // The models on the EVO-X2, for the pickers; null until they answer (then the fields stay typeable).
    // The last list seen is kept, so the pickers work even while the EVO-X2 is out of reach.
    var evoModels by remember { mutableStateOf(brain.ollamaModelsCache.takeIf { it.isNotEmpty() }) }
    var evoLive by remember { mutableStateOf(false) }
    LaunchedEffect(evoUrl) {
        delay(400) // let the address settle while it is being typed
        evoLive = false
        // Ask again every few seconds until it answers (Tailscale or Wi-Fi may come up after the page opens).
        while (true) {
            val fresh = withContext(Dispatchers.IO) { local.ollamaModels() }
                ?.filterNot { it.contains("embed", ignoreCase = true) }?.sorted()
            if (fresh != null) { evoModels = fresh; evoLive = true; brain.ollamaModelsCache = fresh; break }
            delay(5_000)
        }
    }
    var via by remember { mutableStateOf(brain.evoVia) }
    var chatUrl by remember { mutableStateOf(brain.evoChatUrl) }
    var chatPass by remember { mutableStateOf(brain.evoPassword) }
    var chatMem by remember { mutableStateOf(brain.evoMemory) }
    var chatThink by remember { mutableStateOf(brain.evoThink) }
    var chatInfo by remember { mutableStateOf<LocalBrain.EvoState?>(null) }
    var chatNote by remember { mutableStateOf("") }
    var chatAsk by remember { mutableIntStateOf(0) }
    val viaChat = via == "chat"
    LaunchedEffect(via, chatUrl, chatPass, chatAsk) {
        if (!viaChat) return@LaunchedEffect
        delay(500) // let the address and the password settle while they are typed
        // Keep asking: a model that is loading becomes ready, the EVO-X2 may come up later.
        while (true) {
            val r = withContext(Dispatchers.IO) { local.chatState() }
            chatInfo = r.getOrNull()
            chatNote = r.exceptionOrNull()?.let { e -> e.message?.takeIf { it.startsWith("⚠") } ?: "⚠ EVO-X2 se ne javlja. Je li upaljen?" }.orEmpty()
            if (chatInfo?.status == "ready") break
            delay(4_000)
        }
    }
    AppCard {
        CardTitle("EVO-X2")
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            listOf("chat" to "EVO Chat", "ollama" to "Ollama").forEachIndexed { i, (value, label) ->
                SegmentedButton(selected = via == value, onClick = { via = value; brain.evoVia = value },
                    shape = SegmentedButtonDefaults.itemShape(i, 2)) { Text(label) }
            }
        }
        Hint(if (viaChat) "Isto što koristi tvoja EVO aplikacija: njen model, pretraživanje interneta, pamćenje i glas. Radi s bilo koje mreže, bez Tailscalea."
            else "Izravno na Ollamu na EVO-X2. Treba Tailscale na mobitelu.")
        if (viaChat) {
            OutlinedTextField(chatUrl, { chatUrl = it; brain.evoChatUrl = it }, singleLine = true, label = { Text("Adresa") },
                placeholder = { Text(StevoBrain.EVO_CHAT) }, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(chatPass, { chatPass = it; brain.evoPassword = it }, singleLine = true, label = { Text("Lozinka (ista kao za EVO aplikaciju)") },
                visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
            val info = chatInfo
            if (info != null) {
                ChatModelPicker(info) { id ->
                    scope.launch { withContext(Dispatchers.IO) { local.chatSwitch(id) }; delay(800); chatAsk++ }
                }
                Text(when (info.status) {
                    "ready" -> "✓ Spojen. Razmišlja ${info.currentName}."
                    "loading" -> "Spojen. ${info.currentName} se učitava…"
                    else -> "Spojen, ali model nije pokrenut (${info.status})."
                }, style = MaterialTheme.typography.bodySmall)
            } else if (chatNote.isNotEmpty()) Text(chatNote, style = MaterialTheme.typography.bodySmall)
            else Text("Provjeravam…", style = MaterialTheme.typography.bodySmall)
            SwitchRow("Pamćenje EVO-a", "Ono što EVO već zna o tebi iz EVO aplikacije. Stevino vlastito pamćenje radi uz to.", chatMem) { chatMem = it; brain.evoMemory = it }
            SwitchRow("Razmišlja prije odgovora", "Pametniji odgovori, ali nekoliko sekundi tišine prije svakog.", chatThink) { chatThink = it; brain.evoThink = it }
            Hint("Internet pretražuje EVO kad Stevo zaključi da treba. Na \"što vidiš\" ili \"pogledaj ovo\" šalje sliku s kamere (kamera mora biti upaljena). Promjena modela ovdje mijenja ga i u EVO aplikaciji.")
        }
    }
    if (!viaChat) AppCard {
        CardTitle("Ollama na EVO-X2")
        OutlinedTextField(evoUrl, { evoUrl = it; brain.ollamaUrl = it; evoState = "" }, singleLine = true, label = { Text("Adresa") },
            placeholder = { Text("http://100.70.141.124:11434") }, modifier = Modifier.fillMaxWidth())
        ModelPicker("Model za razgovor", evoModel, evoModels) { evoModel = it; brain.ollamaModel = it }
        ModelPicker("Model za gledanje", evoVision, evoModels) { evoVision = it; brain.ollamaVisionModel = it }
        if (!evoLive) Hint(
            if (evoModels == null) "EVO-X2 se još ne javlja (${brain.ollamaUrl}). Je li Tailscale uključen? Dok se ne javi, ime modela možeš upisati ručno."
            else "EVO-X2 se trenutno ne javlja (${brain.ollamaUrl}); popis je od zadnjeg puta. Je li Tailscale uključen?"
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            FilledTonalButton(onClick = {
                evoState = "Provjeravam…"
                scope.launch {
                    val models = withContext(Dispatchers.IO) { local.ollamaModels() }
                    evoState = when {
                        models == null -> "✗ EVO-X2 se ne javlja. Je li upaljen, je li Ollama pokrenuta i je li Tailscale uključen na mobitelu?"
                        else -> {
                            val missing = listOf(brain.ollamaModel, brain.ollamaVisionModel).filter { m -> models.none { it == m || it == "$m:latest" } }
                            "✓ Spojen. Modeli: ${models.joinToString(", ")}" + if (missing.isNotEmpty()) "\n⚠ Nema: ${missing.joinToString(", ")}" else ""
                        }
                    }
                }
            }) { Text("Provjeri vezu") }
        }
        if (evoState.isNotEmpty()) Text(evoState, style = MaterialTheme.typography.bodySmall)
        Hint("Sluša prepoznavanje govora mobitela, govori glasom mobitela. Kad ga pitaš \"što vidiš\" ili \"pogledaj ovo\", šalje sliku s kamere modelu za gledanje (kamera mora biti upaljena).")
    }
    var evoVoice by remember { mutableStateOf(brain.evoVoice) }
    var voiceUrl by remember { mutableStateOf(brain.voiceUrl) }
    var voiceState by remember { mutableStateOf("") }
    AppCard {
        SwitchRow("Glas s EVO-X2", "Ljepši glas (OmniVoice) za EVO-X2, Groq i model na mobitelu. Kad EVO-X2 ne odgovara, govori glasom mobitela.", evoVoice) {
            evoVoice = it; brain.evoVoice = it
        }
        if (evoVoice && viaChat) Hint("Glas dolazi preko EVO Chata. Pali se sam na početku razgovora (oko pola minute); dotad govori glas mobitela.")
        if (evoVoice) {
            if (!viaChat) OutlinedTextField(voiceUrl, { voiceUrl = it; brain.voiceUrl = it; voiceState = "" }, singleLine = true, label = { Text("Adresa glasa") },
                placeholder = { Text("http://100.70.141.124:8002") }, modifier = Modifier.fillMaxWidth())
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(onClick = { voiceState = "Stvaram rečenicu…"; local.testEvoVoice { voiceState = it } }) { Text("Isprobaj glas") }
            }
            if (voiceState.isNotEmpty()) Text(voiceState, style = MaterialTheme.typography.bodySmall)
        }
    }
    var searx by remember { mutableStateOf(brain.searxUrl) }
    var tavily by remember { mutableStateOf(brain.tavilyKey) }
    var tavilySaved by remember { mutableStateOf(brain.tavilyKey.isNotBlank()) }
    var searchState by remember { mutableStateOf("") }
    AppCard {
        CardTitle("Internet (pretraga)")
        Hint("Za EVO-X2, Groq i model na mobitelu: kad treba nešto aktualno (vrijeme, vijesti, rezultati…), Stevo to potraži. Prvo SearXNG na EVO-X2, a ako ne odgovara, Tavily. Gemini ima svoje Google pretraživanje.")
        OutlinedTextField(searx, { searx = it; brain.searxUrl = it; searchState = "" }, singleLine = true, label = { Text("SearXNG adresa") },
            placeholder = { Text("http://100.70.141.124:8080") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(
            tavily, { tavily = it; tavilySaved = false }, singleLine = true, label = { Text("Tavily ključ") }, placeholder = { Text("tvly-…") },
            visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            FilledTonalButton(onClick = { brain.tavilyKey = tavily; tavilySaved = tavily.isNotBlank() }) { Text("Spremi") }
            OutlinedButton(onClick = {
                brain.tavilyKey = tavily; tavilySaved = tavily.isNotBlank()
                searchState = "Tražim…"
                scope.launch {
                    val f = withContext(Dispatchers.IO) { Search.run(brain, "vremenska prognoza Čakovec") }
                    searchState = if (f.text != null) "✓ Radi (${f.source}):\n${f.text.take(220)}…" else "✗ Ne radi: ${f.source}"
                }
            }) { Text("Isprobaj") }
            if (tavilySaved) Text("✓", color = MaterialTheme.colorScheme.primary)
        }
        if (searchState.isNotEmpty()) Text(searchState, style = MaterialTheme.typography.bodySmall)
        Hint("Tavily: besplatan ključ na app.tavily.com, 1.000 pretraga mjesečno, bez kartice.")
    }
    var groqKey by remember { mutableStateOf(brain.groqKey) }
    var groqSaved by remember { mutableStateOf(brain.groqKey.isNotBlank()) }
    var groqModel by remember { mutableStateOf(brain.groqModel) }
    AppCard {
        CardTitle("Groq")
        OutlinedTextField(
            groqKey, { groqKey = it; groqSaved = false }, singleLine = true, label = { Text("API ključ") }, placeholder = { Text("gsk_…") },
            visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(),
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            FilledTonalButton(onClick = { brain.groqKey = groqKey; groqSaved = groqKey.isNotBlank() }) { Text("Spremi") }
            if (groqSaved) Text("   ✓ spremljen", color = MaterialTheme.colorScheme.primary)
        }
        OutlinedTextField(groqModel, { groqModel = it; brain.groqModel = it }, singleLine = true, label = { Text("Model") }, modifier = Modifier.fillMaxWidth())
        Hint("Besplatan ključ, bez kartice: console.groq.com → API Keys. Sluša Whisper, razmišlja model iz polja iznad (zadano OpenAI-jev otvoreni gpt-oss-120b).")
    }
    var kind by remember { mutableStateOf(brain.localModel) }
    val nano by local.nanoState.collectAsState()
    AppCard {
        CardTitle("Model na mobitelu")
        Segments(listOf("gemma" to "Gemma", "nano" to "Gemini Nano"), kind) { kind = it; brain.localModel = it; if (it == "nano") local.refreshNano() }
        if (kind == "nano") {
            Hint("Ugrađen u mobitel: nema preuzimanja od 2,6 GB i prilagođen je Pixelu. Hrvatski mu je možda slabiji; usporedi ga s Gemmom.")
            if (nano.isNotEmpty()) Text(nano, style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { local.refreshNano() }) { Text("Provjeri") }
                if (!local.ready) FilledTonalButton(onClick = { local.refreshNano(download = true) }) { Text("Preuzmi") }
            }
        } else {
            Hint("${LocalBrain.MODEL_NAME}, ${LocalBrain.MODEL_SIZE_TEXT}. Preuzima se jednom, preko Wi-Fija; drži aplikaciju otvorenom dok traje. Može se i doučiti.")
            val p = model.progress
            if (p != null) {
                LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(model.note, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    TextButton(onClick = { local.cancelDownload() }) { Text("Zaustavi") }
                }
            } else {
                if (model.note.isNotEmpty()) Hint(model.note)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (model.ready) {
                        Text("✓ spreman", color = MaterialTheme.colorScheme.primary, modifier = Modifier.weight(1f))
                        TextButton(onClick = { local.deleteModel() }) { Text("Obriši", color = MaterialTheme.colorScheme.error) }
                    } else {
                        FilledTonalButton(onClick = { local.downloadModel() }) { Text("Preuzmi") }
                        OutlinedButton(onClick = a.onImportModel) { Text("Učitaj datoteku") }
                    }
                }
            }
        }
        Hint("Za slušanje koristi prepoznavanje govora mobitela, a govori glasom mobitela (Postavke mobitela → Pretvaranje teksta u govor).")
    }
    AppCard {
        CardTitle("Gemini API ključ")
        OutlinedTextField(
            key, { key = it; saved = false }, singleLine = true, placeholder = { Text("AIza…") },
            visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(),
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            FilledTonalButton(onClick = { brain.apiKey = key; saved = key.isNotBlank() }) { Text("Spremi") }
            if (saved) Text("   ✓ spremljen", color = MaterialTheme.colorScheme.primary)
        }
        Hint("Besplatno ga napraviš na aistudio.google.com → Get API key. Ostaje samo na ovom mobitelu.")
    }
    var smart by remember { mutableStateOf(brain.smart) }
    var search by remember { mutableStateOf(brain.search) }
    AppCard {
        SwitchRow("Pametniji (razmišlja)", "Model koji promisli prije odgovora: bolje razumije i pametnije odgovara, ali malo kasnije počne govoriti.", smart) {
            smart = it; brain.smart = it
        }
        HorizontalDivider()
        var saver by remember { mutableStateOf(brain.saveTokens) }
        SwitchRow("Štedljivo slušanje", "Geminiju šalje zvuk samo dok govoriš, a ne i tišinu. Troši puno manje kvote. Isključi ako te ne čuje kad govoriš tiho.", saver) {
            saver = it; brain.saveTokens = it
        }
        HorizontalDivider()
        SwitchRow("Google pretraživanje", "Zna aktualne stvari: vrijeme, vijesti, rezultate, radno vrijeme…", search) {
            search = it; brain.search = it
        }
    }
    AppCard {
        CardTitle("Modeli")
        Hint("Razgovor: ${(if (smart) StevoBrain.MODEL_SMART else StevoBrain.MODEL).removePrefix("models/")}\nPamćenje (sažeci): ${Memory.SUMMARY_MODEL}")
        Hint("Pretplata Google AI Pro u Gemini aplikaciji ne vrijedi za druge aplikacije; Stevo koristi svoj API ključ.")
    }
}
