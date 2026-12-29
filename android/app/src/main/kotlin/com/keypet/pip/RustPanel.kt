package com.keypet.pip

import android.graphics.BitmapFactory
import android.content.Intent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.style.TextDecoration
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

internal object RustPanelEngine {
    init { System.loadLibrary("pip_panel") }

    @JvmStatic private external fun process(input: String): String

    val guideTargets by lazy { JSONObject(process("""{"op":"guideTargets"}""")) }

    fun render(snapshot: JSONObject, page: String, unlocked: Boolean, local: JSONObject): JSONObject = JSONObject(
        process(JSONObject().put("state", snapshot).put("page", page).put("unlocked", unlocked).put("local", local).toString())
    )

    fun activate(event: JSONObject, fields: JSONObject, value: Any?): JSONObject = JSONObject(
        process(JSONObject().put("op", "activate").put("event", event).put("fields", fields)
            .put("value", value ?: JSONObject.NULL).toString())
    )
}

private fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList()
    else (0 until length()).mapNotNull(::optJSONObject)

private fun JSONObject.string(key: String) = if (isNull(key)) "" else optString(key)
private fun color(hex: String) = Color(android.graphics.Color.parseColor(hex))

private val guideLink = Regex("""\[([^]]+)]\((\w+)\)""")

@Composable
internal fun RustPanel(
    snapshot: JSONObject, dark: Boolean, dispatch: (JSONObject) -> Unit, modifier: Modifier = Modifier,
    request: Intent? = null, overlay: @Composable () -> Unit = {}, consumed: () -> Unit = {},
) {
    var focus by remember { mutableStateOf<Pair<String, String>?>(null) }
    var stack by rememberSaveable { mutableStateOf(arrayListOf("home")) }
    var unlockTaps by remember { mutableIntStateOf(0) }
    var unlocked by rememberSaveable { mutableStateOf(false) }
    val state = remember(snapshot.string("device")) { PanelFields() }
    var dialog by remember { mutableStateOf<PanelConfirmation?>(null) }
    val page = stack.last()
    val local = JSONObject(state.local.toMap())
    val view = remember(snapshot, page, unlocked, local.toString()) {
        val data = if (page == "diagnostics") snapshot else JSONObject().also { filtered ->
            snapshot.keys().forEach { key ->
                if (key != "history" && key != "moods" && key != "knobs" && key != "tune")
                    filtered.put(key, snapshot.get(key))
            }
        }
        RustPanelEngine.render(data, page, unlocked, local)
    }
    val current = view.getString("page")
    val camera = current == "camera"
    val theme = view.getJSONObject("theme")
    val palette = theme.getJSONObject(if (dark) "dark" else "light")
    fun paint(key: String) = color(palette.getString(key))
    val colors = (if (dark) darkColorScheme() else lightColorScheme()).copy(
        background = paint("background"), surface = paint("surface"), onSurface = paint("text"),
        onBackground = paint("text"), onSurfaceVariant = paint("muted"), primary = paint("primary"),
        onPrimary = paint("onPrimary"), primaryContainer = paint("accent"),
        onPrimaryContainer = paint("onAccent"), outline = paint("outline"),
        secondaryContainer = paint("accent"), onSecondaryContainer = paint("onAccent"),
        surfaceContainer = paint("background"), surfaceContainerHigh = paint("surface"),
    )
    val gap = theme.getInt("gap").dp
    val padding = theme.getInt("padding").dp
    val shape = RoundedCornerShape(theme.getInt("radius").dp)

    fun go(page: String, root: Boolean = false) {
        focus = null
        if (page == stack.last()) return
        dialog = null
        unlockTaps = 0
        stack = if (root) arrayListOf(page) else ArrayList(stack + page)
    }

    fun openGuideTarget(id: String) {
        val target = RustPanelEngine.guideTargets.optJSONObject(id) ?: return
        val page = target.getString("page")
        go(page)
        focus = page to target.getString("label")
    }

    LaunchedEffect(request) {
        val uri = request?.data
        if (request?.action == Intent.ACTION_VIEW && uri?.scheme == "pip" && uri.host == "open") {
            openGuideTarget(uri.lastPathSegment.orEmpty())
        }
        if (request != null) consumed()
    }

    fun back() {
        focus = null
        if (camera) dispatch(JSONObject().put("action", "closeCamera"))
        else if (stack.size > 1) stack = ArrayList(stack.dropLast(1))
    }

    fun deliver(event: JSONObject, value: Any?) {
        val payload = RustPanelEngine.activate(event, state.values(event), value)
        when (payload.getString("action")) {
            "guideTarget" -> openGuideTarget(payload.getString("id"))
            "navigate" -> go(payload.getString("page"))
            "draft" -> state.put(payload.getString("id"), value, event.opt("base"))
            "local" -> state.local[payload.getString("id")] = payload.get("value")
            "pick" -> {
                val old = state.local["selected"] as? JSONArray
                val selected = if (old == null) emptyList() else (0 until old.length()).map(old::getInt)
                val id = payload.getInt("id")
                state.local["selected"] = JSONArray(if (id in selected) selected - id else (selected + id).sorted())
            }
            "version" -> {
                unlockTaps++
                if (unlockTaps >= 7 || unlocked) {
                    unlocked = true
                    go("diagnostics")
                }
            }
            else -> dispatch(payload)
        }
    }

    val linked = snapshot.optBoolean("linked")
    val releasesMissing = snapshot.isNull("releases")
    val pushEnabled = snapshot.optBoolean("pushEnabled")
    LaunchedEffect(current) {
        if (current == "updates" && releasesMissing) dispatch(JSONObject().put("action", "checkUpdates"))
    }
    LaunchedEffect(current, linked) {
        if (current == "diagnostics" && linked) dispatch(JSONObject().put("action", "loadDiagnostics"))
    }
    LaunchedEffect(pushEnabled) { if (pushEnabled) state.drafts.remove("secret") }
    BackHandler(enabled = camera || stack.size > 1, onBack = ::back)

    MaterialTheme(colorScheme = colors, shapes = Shapes(medium = RoundedCornerShape(14.dp), large = shape)) {
        overlay()
        Column(modifier.fillMaxWidth().background(colors.background)) {
            BoxWithConstraints(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.TopCenter) {
                val maxContent = maxWidth.coerceAtMost(560.dp)
                Column(Modifier.width(maxContent).fillMaxHeight()) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = padding, vertical = 5.dp).heightIn(min = 60.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (camera || stack.size > 1) {
                            IconButton(onClick = ::back, modifier = Modifier.testTag("panel-back")) {
                                PanelIcon("back", colors.primary, "Назад")
                            }
                        } else {
                            Box(Modifier.size(39.dp).clip(CircleShape).background(colors.primaryContainer), contentAlignment = Alignment.Center) {
                                PanelIcon("pip", colors.onPrimaryContainer)
                            }
                        }
                        Text(view.getString("title"), color = colors.onBackground,
                            style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                    }
                    key(current) {
                        val list = rememberLazyListState()
                        val items = view.optJSONArray("items").objects()
                        val index = items.indexOfFirst { it.string("label") == focus?.second }
                        val pulse = remember { Animatable(0f) }
                        LaunchedEffect(focus, index) {
                            if (focus?.first == current && index >= 0) {
                                list.scrollToItem(index)
                                repeat(3) {
                                    pulse.animateTo(0.22f, tween(260))
                                    pulse.animateTo(0f, tween(450))
                                }
                                focus = null
                            }
                        }
                        LazyColumn(
                            state = list,
                            modifier = Modifier.fillMaxSize().testTag("panel-page"),
                            contentPadding = PaddingValues(start = padding, end = padding, top = 4.dp, bottom = padding),
                            verticalArrangement = Arrangement.spacedBy(gap),
                        ) {
                            itemsIndexed(items) { position, item ->
                                Box {
                                    PanelItem(item, state, theme, shape, padding) { event, value ->
                                        val question = event.optJSONObject("confirm")
                                        if (question != null) dialog = PanelConfirmation(question, event, value)
                                        else deliver(event, value)
                                    }
                                    if (position == index) Box(Modifier.matchParentSize()
                                        .background(colors.primary.copy(alpha = pulse.value), shape))
                                }
                            }
                        }
                    }
                }
            }
            if (!camera && stack.size == 1) {
                NavigationBar(containerColor = colors.surface, windowInsets = WindowInsets(0, 0, 0, 0)) {
                    view.optJSONArray("tabs").objects().forEach { tab ->
                        val destination = tab.getString("page")
                        NavigationBarItem(
                            selected = current == destination, onClick = { go(destination, root = true) },
                            modifier = Modifier.testTag("tab-$destination"),
                            icon = { PanelIcon(tab.getString("icon"), if (current == destination) colors.onPrimaryContainer else colors.onSurfaceVariant) },
                            label = { Text(tab.getString("label"), maxLines = 1) },
                            colors = NavigationBarItemDefaults.colors(selectedTextColor = colors.onSurface,
                                unselectedTextColor = colors.onSurfaceVariant, indicatorColor = colors.primaryContainer),
                        )
                    }
                }
            }
        }
        dialog?.let { confirmation ->
            AlertDialog(onDismissRequest = { dialog = null }, title = { Text(confirmation.question.getString("title")) },
                text = { Text(confirmation.question.getString("description")) },
                dismissButton = { TextButton(onClick = { dialog = null }) { Text("Отмена") } },
                confirmButton = {
                    Button(onClick = {
                        dialog = null
                        deliver(confirmation.event, confirmation.value)
                    }) { Text(confirmation.question.getString("label")) }
                })
        }
    }
}

private data class PanelConfirmation(val question: JSONObject, val event: JSONObject, val value: Any?)

private class PanelFields {
    private data class Draft(val base: Any?, val value: Any?)
    val local = mutableStateMapOf<String, Any>()
    val drafts = mutableStateMapOf<String, Any>()

    fun put(id: String, value: Any?, base: Any?) { drafts[id] = Draft(base, value) }

    fun value(id: String, base: Any?): Any? = (drafts[id] as? Draft)?.takeIf { it.base == base }?.value ?: base

    fun values(event: JSONObject): JSONObject {
        val result = JSONObject()
        fun collect(node: Any?) {
            when (node) {
                is JSONObject -> if (node.has("field")) {
                    val id = node.getString("field")
                    result.put(id, value(id, node.opt("default")))
                } else node.keys().forEach { collect(node.opt(it)) }
                is JSONArray -> (0 until node.length()).forEach { collect(node.opt(it)) }
            }
        }
        collect(event)
        return result
    }
}

@Composable
private fun PanelItem(
    item: JSONObject, state: PanelFields, theme: JSONObject, shape: RoundedCornerShape, padding: androidx.compose.ui.unit.Dp,
    emit: (JSONObject, Any?) -> Unit,
) {
    val label = item.string("label")
    val event = item.optJSONObject("event")
    val enabled = item.optBoolean("enabled", true)
    val children = item.optJSONArray("items").objects()
    val colors = MaterialTheme.colorScheme
    when (item.getString("kind")) {
        "section" -> Surface(Modifier.fillMaxWidth().testTag("section-$label"), shape = shape, color = colors.surface) {
            Column(Modifier.padding(padding), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(label, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                item.string("description").takeIf(String::isNotEmpty)?.let {
                    Text(it, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                }
                children.forEachIndexed { index, child ->
                    key(index, child.string("label")) { PanelItem(child, state, theme, shape, padding, emit) }
                }
            }
        }
        "hero" -> PanelHero(item, theme, shape, padding)
        "text" -> Text(label, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
        "instruction" -> Text(buildAnnotatedString {
            var start = 0
            for (match in guideLink.findAll(label)) {
                append(label.substring(start, match.range.first))
                val (title, id) = match.destructured
                val style = SpanStyle(color = colors.primary, fontWeight = FontWeight.Bold,
                    textDecoration = TextDecoration.Underline)
                withLink(LinkAnnotation.Clickable(id, TextLinkStyles(style)) {
                    emit(JSONObject().put("action", "guideTarget").put("id", id), null)
                }) { append("$title 🔗") }
                start = match.range.last + 1
            }
            append(label.substring(start))
        }, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
        "subtitle" -> Text(label, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        "notice" -> Surface(color = colors.primaryContainer, shape = MaterialTheme.shapes.medium) {
            Text(label, Modifier.fillMaxWidth().padding(12.dp), color = colors.onPrimaryContainer)
        }
        "button" -> {
            val fields = event?.let(state::values)
            val required = event?.optJSONArray("required")
            val complete = required == null || (0 until required.length()).all { fields?.string(required.getString(it))?.isNotBlank() == true }
            val modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("button-$label")
            val click = { event?.let { emit(it, null) }; Unit }
            if (item.optBoolean("primary")) Button(onClick = click, enabled = enabled && complete, modifier = modifier, shape = MaterialTheme.shapes.medium) {
                Text(label)
            } else OutlinedButton(onClick = click, enabled = enabled && complete, modifier = modifier, shape = MaterialTheme.shapes.medium) {
                Text(label)
            }
        }
        "link" -> PanelRow(label, item.string("description"), "next", enabled) { event?.let { emit(it, null) } }
        "expand" -> {
            var open by rememberSaveable { mutableStateOf(false) }
            PanelRow(label, "", if (open) "up" else "down", true) { open = !open }
            if (open) Column(Modifier.fillMaxWidth().padding(start = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                children.forEachIndexed { index, child ->
                    key(index, child.string("label")) { PanelItem(child, state, theme, shape, padding, emit) }
                }
            }
        }
        "input" -> {
            val id = item.getString("id")
            val initial = item.getString("value")
            val type = item.string("inputType")
            OutlinedTextField(
                value = state.value(id, initial).toString(),
                onValueChange = { state.put(id, if (type == "number") it.filter(Char::isDigit).take(2) else it, initial) },
                label = { Text(label) }, modifier = Modifier.fillMaxWidth(), enabled = enabled, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = when (type) {
                    "url" -> KeyboardType.Uri
                    "password" -> KeyboardType.Password
                    "number" -> KeyboardType.Number
                    else -> KeyboardType.Text
                }),
                visualTransformation = if (type == "password") PasswordVisualTransformation() else VisualTransformation.None,
            )
        }
        "toggle" -> Row(Modifier.fillMaxWidth().heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(label, Modifier.weight(1f).padding(end = 10.dp), style = MaterialTheme.typography.bodyLarge)
            Switch(checked = item.optBoolean("value"), enabled = enabled,
                modifier = Modifier.semantics { contentDescription = label },
                onCheckedChange = { event?.let { action -> emit(action, it) } })
        }
        "choice" -> if (event != null) PanelChoice(item, event, state, emit)
        "slider" -> {
            val id = item.string("id")
            val initial = item.getDouble("value")
            val base = if (id.isEmpty()) initial else item.get("value")
            val min = item.getDouble("min").toFloat()
            val max = item.getDouble("max").toFloat()
            var dragging by remember { mutableStateOf<Float?>(null) }
            val value = dragging ?: (state.value(id, base) as Number).toFloat().coerceIn(min, max)
            val unit = item.string("unit")
            val shown = if (unit == "%") "${value.toInt()}%" else String.format(Locale.getDefault(), "%.2f", value)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(label, Modifier.weight(1f))
                Text(shown, color = colors.primary)
            }
            Slider(value = value, enabled = enabled, onValueChange = {
                if (id.isEmpty()) dragging = it else state.put(id, it.toInt(), base)
            }, onValueChangeFinished = {
                if (event != null) emit(event, (dragging ?: value).toDouble())
                dragging = null
            }, valueRange = min..max, steps = item.getInt("steps"),
                modifier = Modifier.semantics { contentDescription = label })
        }
        "progress" -> Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(label, style = MaterialTheme.typography.labelLarge)
            if (item.isNull("value")) LinearProgressIndicator(Modifier.fillMaxWidth())
            else LinearProgressIndicator(progress = { (item.getDouble("value") / 100).toFloat().coerceIn(0f,1f) },
                modifier = Modifier.fillMaxWidth())
        }
        "chart" -> PanelChart(item)
        "image" -> MoodImage(item.string("image"), Modifier.fillMaxWidth().height(116.dp))
    }
}

@Composable
private fun PanelChoice(item: JSONObject, event: JSONObject, state: PanelFields, emit: (JSONObject, Any?) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    var search by rememberSaveable { mutableStateOf("") }
    val options = item.optJSONArray("options").objects()
    val initial = item.opt("value")
    val draft = event.string("action") == "draft"
    val current = if (draft) state.value(event.getString("id"), initial) else initial
    val label = item.getString("label")
    val selected = options.firstOrNull { it.opt("value") == current }?.string("label").orEmpty()
    PanelRow(label, selected.ifEmpty { "Выбрать" }, "down", item.optBoolean("enabled")) { search = ""; open = true }
    if (open) AlertDialog(
        onDismissRequest = { open = false }, title = { Text(label) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (event.optBoolean("search")) OutlinedTextField(search, { search = it }, label = { Text("Поиск") }, singleLine = true)
                val visible = options.filter { it.string("label").contains(search, ignoreCase = true) }
                if (visible.isEmpty()) Text("Ничего не найдено")
                Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                    visible.forEach { option ->
                        val value = option.get("value")
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .testTag("option-${option.getString("label")}")
                            .clickable {
                                val outgoing = if (draft) JSONObject(event.toString()).put("base", initial) else event
                                emit(outgoing, value)
                                open = false
                            }.padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = value == current, onClick = null, modifier = Modifier.padding(end = 12.dp))
                            Text(option.getString("label"))
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { open = false }) { Text("Готово") } },
    )
}

@Composable
private fun PanelRow(label: String, summary: String, icon: String, enabled: Boolean, click: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).clip(MaterialTheme.shapes.medium)
        .clickable(enabled = enabled, role = Role.Button, onClick = click).padding(vertical = 7.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 8.dp)) {
            Text(label, color = colors.onSurface.copy(alpha = if (enabled) 1f else .45f), fontWeight = FontWeight.Medium)
            if (summary.isNotEmpty()) Text(summary, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
        PanelIcon(icon, colors.primary.copy(alpha = if (enabled) 1f else .45f))
    }
}

@Composable
private fun PanelHero(item: JSONObject, theme: JSONObject, shape: RoundedCornerShape, padding: androidx.compose.ui.unit.Dp) {
    val heroText = color(theme.getString("heroText"))
    Surface(Modifier.fillMaxWidth(), shape = shape, color = color(theme.getString("hero"))) {
        Column(Modifier.padding(padding), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Box(Modifier.size(7.dp).clip(CircleShape).background(
                            if (item.optBoolean("online")) color(theme.getString("signal")) else heroText.copy(alpha = .55f)))
                        Text(if (item.optBoolean("online")) "Bluetooth · на связи" else "Bluetooth", color = heroText,
                            style = MaterialTheme.typography.labelMedium)
                    }
                    Text(item.getString("label"), color = heroText, style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.Black)
                    Text(item.getString("connection"), color = heroText.copy(alpha = .83f), style = MaterialTheme.typography.bodySmall)
                    item.string("mood").takeIf(String::isNotEmpty)?.let {
                        Text(it, color = heroText, style = MaterialTheme.typography.labelMedium)
                    }
                }
                Box(Modifier.padding(start = 8.dp).size(114.dp).clip(CircleShape).background(Color.Black), contentAlignment = Alignment.Center) {
                    MoodImage(item.string("image"), Modifier.fillMaxSize())
                }
            }
            HorizontalDivider(color = heroText.copy(alpha = .25f))
            val metrics = item.getJSONArray("metrics")
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (i in 0 until metrics.length()) {
                    val metric = metrics.getJSONArray(i)
                    Column(Modifier.weight(1f)) {
                        Text(metric.getString(0), color = heroText.copy(alpha = .75f), style = MaterialTheme.typography.labelMedium)
                        Text(metric.getString(1), color = heroText, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

@Composable
private fun MoodImage(id: String, modifier: Modifier) {
    val assets = LocalContext.current.assets
    val bitmap = remember(id, assets) {
        runCatching { assets.open("mood-faces/$id.webp").use(BitmapFactory::decodeStream).asImageBitmap() }.getOrNull()
    }
    if (bitmap != null) Image(bitmap, contentDescription = null, modifier = modifier, contentScale = ContentScale.Fit)
}

@Composable
private fun PanelChart(item: JSONObject) {
    val rows = item.getJSONArray("points")
    val palette = item.getJSONArray("colors")
    val colors = (0 until palette.length()).map { color(palette.getString(it)) }
    val legend = item.getJSONArray("legend")
    Canvas(Modifier.fillMaxWidth().height(112.dp).semantics { contentDescription = item.getString("label") }) {
        val start = rows.getJSONArray(0).getDouble(0)
        val end = rows.getJSONArray(rows.length() - 1).getDouble(0)
        colors.forEachIndexed { channel, color ->
            val path = Path()
            for (i in 0 until rows.length()) {
                val row = rows.getJSONArray(i)
                val t = if (end > start) (row.getDouble(0) - start) / (end - start) else i.toDouble() / (rows.length() - 1).coerceAtLeast(1)
                val x = t.toFloat().coerceIn(0f, 1f) * size.width
                val y = (1 - row.getDouble(channel + 1).toFloat().coerceIn(0f, 1f)) * size.height
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                if (rows.length() == 1) drawCircle(color, 2.dp.toPx(), Offset(x, y))
            }
            drawPath(path, color, style = Stroke(2.dp.toPx()))
        }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        colors.forEachIndexed { i, color ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Box(Modifier.size(7.dp).clip(CircleShape).background(color))
                Text(legend.getString(i), style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

@Composable
private fun PanelIcon(icon: String, tint: Color, description: String? = null) {
    Canvas(Modifier.size(24.dp).then(if (description == null) Modifier else Modifier.semantics { contentDescription = description })) {
        val u = size.width / 24
        fun point(x: Int, y: Int) = Offset(x * u, y * u)
        fun line(x: Int, y: Int, xx: Int, yy: Int) = drawLine(tint, point(x, y), point(xx, yy), 1.8f * u, StrokeCap.Round)
        when (icon) {
            "pip" -> {
                drawCircle(tint, 9 * u, style = Stroke(1.7f * u))
                drawOval(tint, point(7, 9), Size(3.2f * u, 5 * u))
                drawOval(tint, point(14, 9), Size(3.2f * u, 5 * u))
            }
            "settings" -> {
                line(4, 6, 20, 6); line(4, 12, 20, 12); line(4, 18, 20, 18)
                drawCircle(tint, 2.4f * u, point(9, 6))
                drawCircle(tint, 2.4f * u, point(15, 12))
                drawCircle(tint, 2.4f * u, point(9, 18))
            }
            "phone" -> {
                drawRoundRect(tint, point(6, 3), Size(12 * u, 18 * u), androidx.compose.ui.geometry.CornerRadius(3 * u), style = Stroke(1.7f * u))
                line(10, 17, 14, 17)
            }
            "more" -> listOf(5, 12, 19).forEach { drawCircle(tint, 1.8f * u, point(it, 12)) }
            "next" -> { line(9, 6, 15, 12); line(15, 12, 9, 18) }
            "up" -> { line(6, 15, 12, 9); line(12, 9, 18, 15) }
            "down" -> { line(6, 9, 12, 15); line(12, 15, 18, 9) }
            "back" -> { line(5, 12, 19, 12); line(5, 12, 11, 6); line(5, 12, 11, 18) }
        }
    }
}
