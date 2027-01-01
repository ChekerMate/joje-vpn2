package ir.joje.vpn2

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.TrafficStats
import android.net.VpnService
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ir.joje.vpn2.core.*
import kotlinx.coroutines.*
import java.io.File

val Teal = Color(0xFF00E5C0); val Pink = Color(0xFFE91E63); val Purple = Color(0xFF7B1FA2)
val CardBg = Color(0xFF141414); val Muted = Color(0xFF9E9E9E)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                MaterialTheme(colorScheme = darkColorScheme(
                    primary = Teal, background = Color.Black, surface = CardBg,
                    onBackground = Color.White, onSurface = Color.White)) { App() }
            }
        }
    }
}

data class UiProfile(val name: String, val raw: String, val core: CoreType)

@Composable
fun App() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var tab by remember { mutableIntStateOf(0) }
    var connected by remember { mutableStateOf(false) }
    var connecting by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("آماده اتصال") }
    var seconds by remember { mutableIntStateOf(0) }
    var profiles by remember { mutableStateOf(loadProfiles(ctx)) }
    var selected by remember { mutableStateOf(profiles.firstOrNull()) }
    var ranked by remember { mutableStateOf<List<Subs.Ranked>>(emptyList()) }
    var geo by remember { mutableStateOf<ir.joje.vpn2.core.IpGeo.Info?>(null) }
    var downRate by remember { mutableStateOf("0 KB/s") }
    var upRate by remember { mutableStateOf("0 KB/s") }
    var downTotal by remember { mutableStateOf("0 KB") }
    var upTotal by remember { mutableStateOf("0 KB") }

    LaunchedEffect(connected) {
        if (!connected) { seconds = 0; geo = null; return@LaunchedEffect }
        launch(Dispatchers.IO) { delay(1500); val g = ir.joje.vpn2.core.IpGeo.fetch()
            withContext(Dispatchers.Main) { geo = g
                if (g == null) status = "وصل شد ✅ ولی IP عمومی خوانده نشد" } }
        val startRx = TrafficStats.getTotalRxBytes(); val startTx = TrafficStats.getTotalTxBytes()
        var lastRx = startRx; var lastTx = startTx
        while (true) {
            delay(1000); seconds++
            val rx = TrafficStats.getTotalRxBytes(); val tx = TrafficStats.getTotalTxBytes()
            downRate = fmtRate(rx - lastRx); upRate = fmtRate(tx - lastTx)
            downTotal = fmtBytes(rx - startRx); upTotal = fmtBytes(tx - startTx)
            lastRx = rx; lastTx = tx
        }
    }

    fun connect(p: UiProfile) {
        val act = ctx as Activity
        val prep = VpnService.prepare(ctx)
        if (prep != null) { act.startActivityForResult(prep, 7); status = "اجازه VPN را بده و دوباره بزن"; return }
        connecting = true; status = "در حال اتصال…"
        scope.launch {
            val core: VpnCore = when (p.core) {
                CoreType.WIREGUARD -> WireGuardCore()
                CoreType.OPENVPN -> OpenVpnCore()
                CoreType.FIREFOX -> FirefoxCore()
                else -> SingBoxCore()
            }
            val msg = when {
                p.core == CoreType.AMNEZIAWG || ConfigParser.isAmneziaWgConf(p.raw) ->
                    ModuleCore.start(ctx, "amneziawg", p.raw)
                Pattng.needsXray(p.raw) -> ModuleCore.start(ctx, "xray", p.raw)
                p.core == CoreType.SSH -> SshCore.start(ctx, Profile(p.name, p.core, p.raw))
                else -> core.start(ctx, Profile(p.name, p.core, p.raw))
            }
            status = msg
            connected = msg.contains("✅") || core.state == CoreState.RUNNING
            connecting = false
            DiagLog.log("connect ${p.name}: $msg")
            learnNetwork(ctx, p.name, connected)
        }
    }
    fun disconnect() {
        scope.launch {
            SingBoxCore().stop(ctx); WireGuardCore().stop(ctx); ModuleCore.stop(ctx); SshCore.stop(ctx)
            connected = false; status = "قطع شد"
        }
    }
    fun lowestPing() {
        status = "در حال جستجوی کمترین پینگ واقعی…"
        scope.launch(Dispatchers.IO) {
            val r = Subs.scoutAll(ctx)
            withContext(Dispatchers.Main) {
                ranked = r
                val best = r.firstOrNull { it.ms != null && !Pattng.needsXray(it.link) }
                    ?: r.firstOrNull { it.ms != null }
                if (best == null) status = "هیچ کانفیگی روی خط تو جواب نداد ❌"
                else {
                    val p = UiProfile(best.name, best.link, CoreType.SING_BOX)
                    selected = p; status = "بهترین: ${best.name} — ${best.ms}ms"
                    connect(p)
                }
            }
        }
    }

    Scaffold(containerColor = Color.Black, bottomBar = {
        NavigationBar(containerColor = Color(0xFF0A0A0A)) {
            listOf("VPN" to Icons.Filled.PowerSettingsNew, "کانفیگ‌ها" to Icons.Filled.Star,
                "موتورها" to Icons.Filled.Speed, "دانلودر" to Icons.Filled.Download,
                "راهنما" to Icons.Filled.Help, "پروفایل" to Icons.Filled.Person
            ).forEachIndexed { i, (label, icon) ->
                NavigationBarItem(selected = tab == i, onClick = { tab = i },
                    icon = { Icon(icon, label) }, label = { Text(label, fontSize = 11.sp) },
                    colors = NavigationBarItemDefaults.colors(
                        selectedIconColor = Teal, selectedTextColor = Teal,
                        indicatorColor = Color(0xFF1A1A1A), unselectedIconColor = Muted,
                        unselectedTextColor = Muted))
            }
        }
    }) { pad ->
        Box(Modifier.padding(pad).fillMaxSize().background(Color.Black)) {
            when (tab) {
                0 -> Home(connected, connecting, seconds, selected, status, geo,
                    downRate, upRate, downTotal, upTotal,
                    onPower = { if (connected) disconnect() else selected?.let { connect(it) } ?: lowestPing() },
                    onLowest = { lowestPing() }, onPick = { tab = 1 })
                1 -> Configs(profiles, ranked, status,
                    onSelect = { selected = it; tab = 0 },
                    onAdd = { profiles = profiles + it; saveProfiles(ctx, profiles) },
                    onScout = { lowestPing() })
                2 -> Engines()
                3 -> Downloader()
                4 -> Guide()
                else -> ProfileTab(ctx, profiles.size)
            }
        }
    }
}

fun fmtRate(b: Long) = if (b < 1024) "$b B/s" else if (b < 1024 * 1024) "%.1f KB/s".format(b / 1024.0) else "%.1f MB/s".format(b / 1048576.0)
fun fmtBytes(b: Long) = if (b < 1024) "$b B" else if (b < 1024 * 1024) "%.1f KB".format(b / 1024.0) else "%.1f MB".format(b / 1048576.0)
fun fmtTime(s: Int) = "%02d:%02d:%02d".format(s / 3600, s % 3600 / 60, s % 60)

@Composable
fun Home(connected: Boolean, connecting: Boolean, seconds: Int, selected: UiProfile?,
         status: String, geo: ir.joje.vpn2.core.IpGeo.Info?, dr: String, ur: String, dt: String, ut: String,
         onPower: () -> Unit, onLowest: () -> Unit, onPick: () -> Unit) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically) {
                Icon(if (connected) Icons.Filled.Lock else Icons.Filled.LockOpen, null,
                    tint = if (connected) Teal else Muted)
                Spacer(Modifier.width(8.dp))
                Text(if (connected) "محافظت شده" else "محافظت نشده",
                    fontSize = 22.sp, fontWeight = FontWeight.Bold)
                if (connected) Text("  |  ${fmtTime(seconds)}", fontSize = 20.sp, color = Muted)
            }
        }
        item { WorldMap(connected, geo) }
        if (connected) item {
            Text(if (geo != null) "IP شما: ${geo.ip} • ${geo.country}${if (geo.city.isNotEmpty()) "، ${geo.city}" else ""}"
                 else "در حال خواندن IP عمومی…", color = Teal, fontSize = 14.sp)
        }
        item {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                Box(Modifier.size(168.dp).clip(CircleShape)
                    .background(Color.Black)
                    .clickable { onPower() }, contentAlignment = Alignment.Center) {
                    Canvas(Modifier.size(168.dp)) {
                        drawCircle(color = when { connected -> Teal; connecting -> Color(0xFFFFB800); else -> Color(0xFF2A2A2A) },
                            style = Stroke(width = 10f))
                    }
                    Icon(Icons.Filled.PowerSettingsNew, "اتصال", Modifier.size(72.dp),
                        tint = when { connected -> Teal; connecting -> Color(0xFFFFB800); else -> Muted })
                }
            }
        }
        item { Text(status, color = Muted, modifier = Modifier.fillMaxWidth()) }
        item {
            Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                .background(Brush.horizontalGradient(listOf(Pink, Purple)))
                .clickable { onLowest() }.padding(16.dp)) {
                Column {
                    Text("⚡ کمترین پینگ", fontWeight = FontWeight.Bold, fontSize = 18.sp)
                    Text("کانفیگ رایگان: ساب‌های داخلی + تست واقعی روی خط تو + پشتیبان خودکار",
                        fontSize = 13.sp, color = Color(0xFFFFE0EC))
                }
            }
        }
        item {
            Card(colors = CardDefaults.cardColors(containerColor = CardBg),
                modifier = Modifier.fillMaxWidth().clickable { onPick() }) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(flagOf(selected?.name ?: ""), fontSize = 28.sp)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text("کانفیگ انتخاب‌شده", color = Muted, fontSize = 13.sp)
                        Text(selected?.name ?: "هنوز انتخاب نشده — کمترین پینگ را بزن",
                            fontWeight = FontWeight.Bold)
                    }
                    Icon(Icons.Filled.ChevronLeft, null, tint = Muted)
                }
            }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Card(colors = CardDefaults.cardColors(containerColor = CardBg), modifier = Modifier.weight(1f)) {
                    Column(Modifier.padding(16.dp)) {
                        Text("موتور اتصال", color = Muted, fontSize = 13.sp)
                        Text(selected?.core?.fa ?: "sing-box", fontWeight = FontWeight.Bold)
                    }
                }
                Card(colors = CardDefaults.cardColors(containerColor = CardBg), modifier = Modifier.weight(1f)) {
                    Column(Modifier.padding(16.dp)) {
                        Text("زمان محافظت", color = Muted, fontSize = 13.sp)
                        Text(fmtTime(seconds), fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Card(colors = CardDefaults.cardColors(containerColor = CardBg), modifier = Modifier.weight(1f)) {
                    Column(Modifier.padding(16.dp)) {
                        Text("⬇ دانلود", color = Muted, fontSize = 13.sp)
                        Text(dr, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                        Text(dt, color = Muted, fontSize = 12.sp)
                    }
                }
                Card(colors = CardDefaults.cardColors(containerColor = CardBg), modifier = Modifier.weight(1f)) {
                    Column(Modifier.padding(16.dp)) {
                        Text("⬆ آپلود", color = Muted, fontSize = 13.sp)
                        Text(ur, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                        Text(ut, color = Muted, fontSize = 12.sp)
                    }
                }
            }
        }
    }
}

fun flagOf(name: String): String {
    val n = name.lowercase()
    return when {
        "nl" in n || "nether" in n || "هلند" in n -> "🇳🇱"
        "us" in n || "آمریکا" in n -> "🇺🇸"
        "jp" in n || "japan" in n || "ژاپن" in n -> "🇯🇵"
        "se" in n || "sweden" in n || "سوئد" in n -> "🇸🇪"
        "de" in n || "german" in n || "آلمان" in n -> "🇩🇪"
        "fr" in n || "france" in n || "فرانسه" in n -> "🇫🇷"
        else -> "🌍"
    }
}

@Composable
fun MapCanvas(connected: Boolean, name: String) {
    Canvas(Modifier.fillMaxWidth().height(220.dp)) {
        // stylized dark continent silhouettes (offline, no tiles)
        val land = Color(0xFF1C1C1C)
        fun blob(cx: Float, cy: Float, r: Float) {
            val p = Path()
            for (i in 0..10) {
                val a = i * 0.628f; val rr = r * (0.7f + 0.3f * kotlin.math.sin(i * 2.3f))
                val x = cx + rr * kotlin.math.cos(a) * 1.4f; val y = cy + rr * kotlin.math.sin(a)
                if (i == 0) p.moveTo(x, y) else p.lineTo(x, y)
            }
            p.close(); drawPath(p, land)
        }
        blob(size.width * 0.25f, size.height * 0.35f, 60f)
        blob(size.width * 0.52f, size.height * 0.30f, 45f)
        blob(size.width * 0.72f, size.height * 0.45f, 70f)
        blob(size.width * 0.45f, size.height * 0.72f, 40f)
        val iran = Offset(size.width * 0.60f, size.height * 0.42f)
        val dest = Offset(size.width * 0.42f, size.height * 0.28f)
        if (connected) {
            // dashed pink arc iran -> server
            var prev = iran
            for (i in 1..24) {
                val t = i / 24f
                val x = iran.x + (dest.x - iran.x) * t
                val y = iran.y + (dest.y - iran.y) * t - 70f * kotlin.math.sin(t * 3.14f)
                if (i % 2 == 0) drawLine(Pink, prev, Offset(x, y), strokeWidth = 3f)
                prev = Offset(x, y)
            }
            drawCircle(Teal, 26f, dest, alpha = 0.25f)
            drawCircle(Teal, 10f, dest)
        }
        drawCircle(Color.White, 6f, iran)
    }
}

@Composable
fun Configs(profiles: List<UiProfile>, ranked: List<Subs.Ranked>, status: String,
            onSelect: (UiProfile) -> Unit, onAdd: (UiProfile) -> Unit, onScout: () -> Unit) {
    val ctx = LocalContext.current; val scope = rememberCoroutineScope()
    var input by remember { mutableStateOf("") }
    var msg by remember { mutableStateOf("") }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item { Text("کانفیگ‌ها", fontSize = 22.sp, fontWeight = FontWeight.Bold) }
        item {
            OutlinedTextField(input, { input = it }, Modifier.fillMaxWidth(),
                label = { Text("کانفیگ یا لینک اشتراک (BPB و…)") }, minLines = 2)
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    val t = input.trim()
                    scope.launch(Dispatchers.IO) {
                        val links = when {
                            t.startsWith("http") -> try { ConfigParser.fetchSubscription(t).links } catch (e: Exception) { emptyList() }
                            t.contains("[Interface]") || t.startsWith("{") -> listOf(t)
                            else -> ConfigParser.expandSubscription(t).ifEmpty { listOf(t) }
                        }
                        withContext(Dispatchers.Main) {
                            links.forEach { l ->
                                val core = ConfigParser.detect(l) ?: CoreType.SING_BOX
                                onAdd(UiProfile(ConfigParser.nameOf(l), l, core))
                            }
                            msg = if (links.isEmpty()) "چیزی خوانده نشد ❌" else "${links.size} کانفیگ اضافه شد ✅"
                            input = ""
                        }
                    }
                }) { Text("افزودن") }
                OutlinedButton(onClick = {
                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    input = cm.primaryClip?.getItemAt(0)?.text?.toString() ?: ""
                }) { Text("از کلیپ‌بورد") }
                OutlinedButton(onClick = onScout) { Text("⚡ تست همه") }
            }
        }
        if (msg.isNotEmpty()) item { Text(msg, color = Teal) }
        item { Text("کانفیگ رایگان (ساب‌های داخلی، رفرش ساعتی)", fontWeight = FontWeight.Bold) }
        items(Subs.builtins) { b ->
            Card(colors = CardDefaults.cardColors(containerColor = CardBg), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp)) {
                    Text(b.name, fontWeight = FontWeight.Bold)
                    Text(b.note, color = Muted, fontSize = 13.sp)
                }
            }
        }
        if (ranked.isNotEmpty()) {
            item { Text("نتیجه تست روی خط تو", fontWeight = FontWeight.Bold) }
            items(ranked.take(30)) { r ->
                Card(colors = CardDefaults.cardColors(containerColor = CardBg),
                    modifier = Modifier.fillMaxWidth().clickable {
                        onSelect(UiProfile(r.name, r.link, CoreType.SING_BOX))
                    }) {
                    Row(Modifier.padding(14.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text("${flagOf(r.name)} ${r.name}")
                            Text("${r.sub}${if (Pattng.needsXray(r.link)) " • PattNG/Xray" else ""}",
                                color = Muted, fontSize = 12.sp)
                        }
                        Text(if (r.ms != null) "${r.ms}ms" else "نرسید",
                            color = if (r.ms != null) Teal else Pink, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
        item { Text("کانفیگ‌های من", fontWeight = FontWeight.Bold) }
        items(profiles) { p ->
            Card(colors = CardDefaults.cardColors(containerColor = CardBg),
                modifier = Modifier.fillMaxWidth().clickable { onSelect(p) }) {
                Row(Modifier.padding(14.dp)) {
                    Text("${flagOf(p.name)} ", fontSize = 20.sp)
                    Column { Text(p.name, fontWeight = FontWeight.Bold)
                        Text(p.core.fa, color = Muted, fontSize = 12.sp) }
                }
            }
        }
    }
}

@Composable
fun Engines() {
    val ctx = LocalContext.current; val scope = rememberCoroutineScope()
    var msg by remember { mutableStateOf("") }
    var refresh by remember { mutableIntStateOf(0) }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item { Text("موتورها", fontSize = 22.sp, fontWeight = FontWeight.Bold) }
        item { Text("همه موتورها اینجان؛ سنگین‌ها ماژول قابل دانلودن تا APK پایه سبک بمونه. مجموع همه ماژول‌ها می‌تونه از ۱۵۰ مگ بگذره، خودت انتخاب می‌کنی کدوم رو بگیری.",
            color = Muted, fontSize = 13.sp) }
        if (msg.isNotEmpty()) item { Text(msg, color = Teal) }
        item { Text("ماژول‌های قابل دانلود", fontWeight = FontWeight.Bold) }
        items(Modules.catalog) { m ->
            val installed = remember(refresh) { Modules.installed(ctx, m) }
            Card(colors = CardDefaults.cardColors(containerColor = CardBg), modifier = Modifier.fillMaxWidth()) {
                Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(m.fa, fontWeight = FontWeight.Bold)
                        Text("~${m.sizeMb} مگ${if (m.note.isNotEmpty()) " • ${m.note}" else ""}",
                            color = Muted, fontSize = 12.sp)
                    }
                    if (installed && m.id == "warp") Button(onClick = {
                        msg = "در حال اتصال WARP… (ثبت رایگان، شرایط Cloudflare)"
                        scope.launch(Dispatchers.IO) {
                            val r = ModuleCore.start(ctx, "warp")
                            withContext(Dispatchers.Main) { msg = r }
                        }
                    }) { Text("اتصال WARP") }
                    else if (installed && m.id == "tor") Button(onClick = {
                        msg = "در حال اتصال Tor با Snowflake… بوت‌استرپ تا ۲ دقیقه طول می‌کشد، صبر کن 🐢"
                        scope.launch(Dispatchers.IO) {
                            val r = ModuleCore.start(ctx, "tor")
                            withContext(Dispatchers.Main) { msg = r }
                        }
                    }) { Text("اتصال Tor") }
                    else if (installed) Text("نصب شده ✅", color = Teal)
                    else Button(onClick = {
                        msg = "در حال دانلود ${m.fa}…"
                        scope.launch(Dispatchers.IO) {
                            val r = Modules.download(ctx, m) {}
                            withContext(Dispatchers.Main) { msg = r; refresh++ }
                        }
                    }) { Text("دانلود") }
                }
            }
        }
        item { Text("کاتالوگ کامل", fontWeight = FontWeight.Bold) }
        items(EngineCatalog.engines) { e ->
            Card(colors = CardDefaults.cardColors(containerColor = CardBg), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp)) {
                    Row { Text(e.name, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        Text(e.status.fa, fontSize = 12.sp, color = Teal) }
                    Text(e.fa, color = Muted, fontSize = 13.sp)
                }
            }
        }
    }
}

@Composable
fun Downloader() {
    val ctx = LocalContext.current; val scope = rememberCoroutineScope()
    var link by remember { mutableStateOf("") }
    var assets by remember { mutableStateOf<List<GhDownloader.Asset>>(emptyList()) }
    var msg by remember { mutableStateOf("") }
    var progress by remember { mutableStateOf<Float?>(null) }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item { Text("دانلودر گیت‌هاب", fontSize = 22.sp, fontWeight = FontWeight.Bold) }
        item { OutlinedTextField(link, { link = it }, Modifier.fillMaxWidth(),
            label = { Text("لینک ریپو یا ریلیز گیت‌هاب") }) }
        item { Button(onClick = {
            val repo = GhDownloader.parseRepo(link)
            if (repo == null) { msg = "لینک گیت‌هاب نیست ❌"; return@Button }
            msg = "در حال خواندن ریلیزها…"
            scope.launch(Dispatchers.IO) {
                try {
                    val rels = GhDownloader.releases(repo)
                    withContext(Dispatchers.Main) {
                        assets = rels.flatMap { it.assets } + GhDownloader.sourceZip(repo)
                        msg = if (rels.isEmpty()) "ریلیز ندارد؛ سورس پروژه هست" else "${rels.size} ریلیز پیدا شد"
                    }
                } catch (e: Exception) {
                    withContext(Dispatchers.Main) { msg = "خطا: ${e.message}" }
                }
            }
        }) { Text("لیست فایل‌ها") } }
        if (msg.isNotEmpty()) item { Text(msg, color = Teal) }
        progress?.let { p -> item {
            if (p >= 0) LinearProgressIndicator(progress = { p }, Modifier.fillMaxWidth())
            else LinearProgressIndicator(Modifier.fillMaxWidth())
        } }
        items(assets) { a ->
            Card(colors = CardDefaults.cardColors(containerColor = CardBg),
                modifier = Modifier.fillMaxWidth().clickable {
                    scope.launch(Dispatchers.IO) {
                        try {
                            val f = GhDownloader.download(a, File(ctx.getExternalFilesDir(null), "downloads")) { pr ->
                                scope.launch(Dispatchers.Main) { progress = pr }
                            }
                            withContext(Dispatchers.Main) {
                                progress = null; msg = "دانلود شد ✅ ${f.name} (${fmtBytes(f.length())})"
                            }
                        } catch (e: Exception) {
                            withContext(Dispatchers.Main) { progress = null; msg = "خطا: ${e.message}" }
                        }
                    }
                }) {
                Row(Modifier.padding(14.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(a.name, fontWeight = FontWeight.Bold)
                        Text("${a.tag}${if (a.size > 0) " • ${fmtBytes(a.size)}" else ""}",
                            color = Muted, fontSize = 12.sp)
                    }
                    Icon(Icons.Filled.Download, null, tint = Teal)
                }
            }
        }
    }
}

@Composable
fun Guide() {
    val ctx = LocalContext.current
    var log by remember { mutableStateOf(DiagLog.dump()) }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item { Text("راهنما و عیب‌یابی", fontSize = 22.sp, fontWeight = FontWeight.Bold) }
        item { Text("۱. کمترین پینگ را بزن؛ کانفیگ رایگان روی خط خودت تست و بهترین وصل می‌شود.\n" +
            "۲. کانفیگ خودت (BPB، پروتون) را در کانفیگ‌ها بچسبان.\n" +
            "۳. اگر وایرگارد وصل شد ولی سایت نیامد، UDP فیلتر است؛ BPB/sing-box راه درست است.\n" +
            "۴. خطا داشتی، لاگ زیر را کپی کن و برای میوز بفرست.", color = Muted) }
        item { Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { log = DiagLog.dump() }) { Text("تازه‌سازی لاگ") }
            OutlinedButton(onClick = {
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("log", log))
            }) { Text("کپی لاگ") }
        } }
        item { Text(log.ifEmpty { "لاگی نیست" }, fontSize = 12.sp, color = Muted) }
    }
}

@Composable
fun ProfileTab(ctx: Context, count: Int) {
    val prefs = ctx.getSharedPreferences("joje", Context.MODE_PRIVATE)
    var email by remember { mutableStateOf(prefs.getString("ff_email", "") ?: "") }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item { Text("پروفایل", fontSize = 22.sp, fontWeight = FontWeight.Bold) }
        item { Text("کانفیگ‌های ذخیره‌شده: $count", color = Muted) }
        item { Text("🦊 فایرفاکس VPN (Arman)", fontWeight = FontWeight.Bold) }
        item { OutlinedTextField(email, { email = it }, Modifier.fillMaxWidth(),
            label = { Text("ایمیل حساب فایرفاکس") }) }
        item { Button(onClick = { prefs.edit().putString("ff_email", email).apply() }) {
            Text("ذخیره ایمیل") } }
        item { Text("هسته فایرفاکس مرحله ۴ می‌آید؛ رمزت را اینجا نزن، ورود داخل خود هسته انجام می‌شود.",
            color = Muted, fontSize = 13.sp) }
        item { Text("جوجه VPN نسخه ۱.۴.۰ — ساخته‌شده برای جوجه 🐣", color = Muted, fontSize = 12.sp) }
    }
}

fun loadProfiles(ctx: Context): List<UiProfile> {
    val out = mutableListOf<UiProfile>()
    // private APK only: embedded Proton configs in assets/private/
    try {
        ctx.assets.list("private")?.filter { it.endsWith(".conf") }?.forEach { f ->
            val raw = ctx.assets.open("private/$f").bufferedReader().readText()
            val name = when {
                "nl" in f -> "پروتون هلند"; "us" in f -> "پروتون آمریکا"; "jp" in f -> "پروتون ژاپن"
                else -> f.removeSuffix(".conf")
            }
            out += UiProfile(name, raw, CoreType.WIREGUARD)
        }
    } catch (e: Exception) { }
    val prefs = ctx.getSharedPreferences("joje", Context.MODE_PRIVATE)
    prefs.getString("profiles", "")?.lines()?.filter { it.isNotBlank() }?.forEach { line ->
        val parts = line.split("\t", limit = 3)
        if (parts.size == 3) out += UiProfile(parts[0], parts[2].replace("\\n", "\n"),
            runCatching { CoreType.valueOf(parts[1]) }.getOrDefault(CoreType.SING_BOX))
    }
    return out
}

fun saveProfiles(ctx: Context, profiles: List<UiProfile>) {
    val user = profiles.filter { !it.name.startsWith("پروتون") }
    ctx.getSharedPreferences("joje", Context.MODE_PRIVATE).edit()
        .putString("profiles", user.joinToString("\n") {
            "${it.name}\t${it.core.name}\t${it.raw.replace("\n", "\\n")}" }).apply()
}

/** Per-network learning (local only): remember which config worked. */
fun learnNetwork(ctx: Context, name: String, ok: Boolean) {
    val prefs = ctx.getSharedPreferences("joje", Context.MODE_PRIVATE)
    val key = "learn_${name.hashCode()}"
    val score = prefs.getInt(key, 0) + if (ok) 1 else -1
    prefs.edit().putInt(key, score).apply()
}
