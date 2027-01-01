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
import androidx.compose.foundation.border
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
// MLM-inspired palette (own implementation; mlmvpn credited in README).
val Slate = Color(0xFF1B2027); val Blue = Color(0xFF2E7CF6); val Green = Color(0xFF22C55E)
val CardBg = Color(0xFF242B36); val Muted = Color(0xFF9AA7B8)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                MaterialTheme(colorScheme = darkColorScheme(
                    primary = Blue, background = Slate, surface = CardBg,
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
        selected = p; tab = 0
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
                p.core == CoreType.OPENVPN -> ModuleCore.startTunOwner(ctx, "openvpn", p.raw)
                p.raw.contains("proxies:") || p.raw.contains("proxy-providers:") ->
                    ModuleCore.start(ctx, "mihomo", p.raw)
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
            SingBoxCore().stop(ctx); WireGuardCore().stop(ctx); ModuleCore.stop(ctx); ModuleCore.stopTunOwners(ctx); SshCore.stop(ctx); SlipstreamCore.stop()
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

    fun connectModule(id: String) {
        val m = Modules.catalog.first { it.id == id }
        if (!Modules.installed(ctx, m)) {
            tab = 2; status = "اول ماژول ${m.fa} را از این صفحه دانلود کن (${m.sizeMb} مگ)"
            return
        }
        tab = 0; connecting = true
        status = if (id == "tor") "در حال اتصال Tor با Snowflake… تا ۲ دقیقه صبر کن 🐢"
                 else "در حال اتصال ${m.fa}…"
        scope.launch(Dispatchers.IO) {
            val r = ModuleCore.start(ctx, id)
            withContext(Dispatchers.Main) {
                status = r; connected = r.contains("✅"); connecting = false
            }
        }
    }
    fun onTile(id: String) {
        when (id) {
            "lowest" -> lowestPing()
            "configs", "wireguard", "ssh" -> tab = 1
            "tor", "warp" -> connectModule(id)
            "xray", "amneziawg", "engines" -> tab = 2
            "downloader" -> tab = 3
            "guide" -> tab = 4
            "profile" -> tab = 5
        }
    }

    Scaffold(containerColor = Slate, bottomBar = {
        Box(Modifier.fillMaxWidth().background(Slate)
            .padding(horizontal = 14.dp, vertical = 10.dp)) {
        NavigationBar(containerColor = CardBg,
            modifier = Modifier.clip(RoundedCornerShape(28.dp))) {
            listOf("خانه" to Icons.Filled.Home, "کانفیگ‌ها" to Icons.Filled.Star,
                "موتورها" to Icons.Filled.Speed, "دانلودر" to Icons.Filled.Download
            ).forEachIndexed { i, (label, icon) ->
                NavigationBarItem(selected = tab == i, onClick = { tab = i },
                    icon = { Icon(icon, label) }, label = { Text(label, fontSize = 11.sp) },
                    colors = NavigationBarItemDefaults.colors(
                        selectedIconColor = Teal, selectedTextColor = Teal,
                        indicatorColor = Color(0xFF1A1A1A), unselectedIconColor = Muted,
                        unselectedTextColor = Muted))
            }
        }
        }
    }) { pad ->
        Box(Modifier.padding(pad).fillMaxSize().background(Slate)) {
            when (tab) {
                0 -> Home(connected, connecting, seconds, selected, status, geo,
                    downRate, upRate, downTotal, upTotal,
                    onPower = { if (connected) disconnect() else selected?.let { connect(it) } ?: lowestPing() },
                    onLowest = { lowestPing() }, onPick = { tab = 1 },
                    onTile = { onTile(it) })
                1 -> Configs(profiles, ranked, status, selected,
                    onSelect = { connect(it) },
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
         onPower: () -> Unit, onLowest: () -> Unit, onPick: () -> Unit,
         onTile: (String) -> Unit) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        // MLM-style connection card (own implementation, design inspired
        // by mlmvpn/mlmvpn_android — credited in README/NOTICE).
        item {
            Card(shape = RoundedCornerShape(28.dp),
                colors = CardDefaults.cardColors(containerColor = CardBg),
                modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(52.dp).clip(RoundedCornerShape(16.dp))
                            .background(Blue), contentAlignment = Alignment.Center) {
                            Text("🐣", fontSize = 26.sp)
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(selected?.name ?: "جوجه VPN",
                                fontWeight = FontWeight.Bold, fontSize = 18.sp)
                            Text("آخرین روش استفاده‌شده: ${selected?.core?.fa ?: "sing-box"}",
                                color = Muted, fontSize = 13.sp)
                        }
                        Box(Modifier.clip(RoundedCornerShape(50))
                            .background(if (connected) Green else Color(0xFF3A4353))
                            .padding(horizontal = 14.dp, vertical = 6.dp)) {
                            Text(when { connected -> "وصل"; connecting -> "در حال اتصال…"; else -> "قطع" },
                                color = Color.White, fontSize = 13.sp,
                                fontWeight = FontWeight.Bold)
                        }
                    }
                    WorldMap(connected, geo)
                    if (connected) Text(
                        if (geo != null) "IP شما: ${geo.ip} • ${geo.country}${if (geo.city.isNotEmpty()) "، ${geo.city}" else ""} • ${fmtTime(seconds)}"
                        else "در حال خواندن IP عمومی…", color = Teal, fontSize = 14.sp)
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Box(Modifier.size(132.dp).clip(CircleShape)
                                .background(when { connected -> Green; connecting -> Color(0xFFFFB800); else -> Blue })
                                .clickable { onPower() },
                                contentAlignment = Alignment.Center) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Icon(Icons.Filled.PowerSettingsNew,
                                        if (connected) "قطع" else "اتصال",
                                        Modifier.size(46.dp), tint = Color.White)
                                    Text(if (connected) "قطع" else "اتصال",
                                        color = Color.White, fontWeight = FontWeight.Bold,
                                        fontSize = 17.sp)
                                }
                            }
                            Spacer(Modifier.height(8.dp))
                            Text(if (connected) "محافظت شده‌ای 🐣"
                                 else "دکمه آبی را بزن، یا از موتورهای پایین یکی را انتخاب کن",
                                color = Muted, fontSize = 13.sp)
                        }
                    }
                    Text(status, color = Muted, fontSize = 14.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("⬇ $dr ($dt)", color = Muted, fontSize = 13.sp)
                        Text("⬆ $ur ($ut)", color = Muted, fontSize = 13.sp)
                    }
                }
            }
        }
        // Search pill + page dots (MLM home affordances, ours navigate).
        item {
            Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(50))
                .background(CardBg).clickable { onPick() }
                .padding(horizontal = 18.dp, vertical = 13.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Search, null, tint = Muted)
                    Spacer(Modifier.width(10.dp))
                    Text("جستجو در کانفیگ‌ها و ساب‌های رایگان…", color = Muted)
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(Blue))
                Spacer(Modifier.width(6.dp))
                Box(Modifier.size(8.dp).clip(CircleShape).background(Color(0xFF3A4353)))
                Spacer(Modifier.width(6.dp))
                Box(Modifier.size(8.dp).clip(CircleShape).background(Color(0xFF3A4353)))
            }
        }
        // iPhone-style engine grid: squircle tiles, Persian labels.
        item {
            val tiles = listOf(
                Tile("lowest", "کمترین پینگ", Icons.Filled.Bolt, Color(0xFFFF9500)),
                Tile("configs", "کانفیگ رایگان", Icons.Filled.CardGiftcard, Color(0xFF34C759)),
                Tile("tor", "تور", Icons.Filled.VisibilityOff, Color(0xFF7D4698)),
                Tile("warp", "وارپ", Icons.Filled.Cloud, Color(0xFFF6821F)),
                Tile("xray", "Xray", Icons.Filled.RocketLaunch, Color(0xFF0A84FF)),
                Tile("amneziawg", "AmneziaWG", Icons.Filled.Shield, Color(0xFF30B0C7)),
                Tile("wireguard", "وایرگارد", Icons.Filled.Lock, Color(0xFF88171A)),
                Tile("ssh", "SSH", Icons.Filled.Terminal, Color(0xFF48484A)),
                Tile("engines", "موتورها", Icons.Filled.Speed, Color(0xFF5E5CE6)),
                Tile("downloader", "دانلودر گیت‌هاب", Icons.Filled.Download, Color(0xFF24292E)),
                Tile("guide", "راهنما", Icons.Filled.Help, Color(0xFF64D2FF)),
                Tile("profile", "پروفایل", Icons.Filled.Person, Color(0xFFFF6482)),
            )
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                tiles.chunked(4).forEach { row ->
                    Row(Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween) {
                        row.forEach { t ->
                            Column(Modifier.width(76.dp).clickable { onTile(t.id) },
                                horizontalAlignment = Alignment.CenterHorizontally) {
                                Box(Modifier.size(62.dp).clip(RoundedCornerShape(22.dp))
                                    .background(t.color),
                                    contentAlignment = Alignment.Center) {
                                    Icon(t.icon, t.label, Modifier.size(30.dp),
                                        tint = Color.White)
                                }
                                Spacer(Modifier.height(6.dp))
                                Text(t.label, fontSize = 12.sp, color = Color.White,
                                    maxLines = 1)
                            }
                        }
                    }
                }
            }
        }
    }
}

data class Tile(val id: String, val label: String,
                val icon: androidx.compose.ui.graphics.vector.ImageVector,
                val color: Color)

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
fun RankedRow(r: Subs.Ranked, isSelected: Boolean, isBest: Boolean,
              onSelect: (UiProfile) -> Unit) {
    Card(shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = CardBg),
        modifier = Modifier.fillMaxWidth()
            .then(if (isSelected || isBest)
                Modifier.border(2.dp, Teal, RoundedCornerShape(18.dp)) else Modifier)
            .clickable { onSelect(UiProfile(r.name, r.link, CoreType.SING_BOX)) }) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(44.dp).clip(RoundedCornerShape(14.dp))
                .background(if (r.ms != null) Green else Color(0xFF3A4353)),
                contentAlignment = Alignment.Center) {
                Icon(if (isSelected) Icons.Filled.CheckCircle else Icons.Filled.Public,
                    null, tint = Color.White)
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text("${flagOf(r.name)} ${r.name}" +
                    if (isBest) "  ⭐ بهترین" else "",
                    fontWeight = FontWeight.Bold)
                Text("${r.sub}${if (Pattng.needsXray(r.link)) " • PattNG/Xray" else ""}" +
                    if (isSelected) " • انتخاب شد ✅" else " • بزن تا وصل شود",
                    color = if (isSelected) Teal else Muted, fontSize = 12.sp)
            }
            Text(if (r.ms != null) "${r.ms}ms" else "نرسید",
                color = if (r.ms != null) Teal else Pink,
                fontWeight = FontWeight.Bold)
            Icon(Icons.Filled.ChevronLeft, null, tint = Muted)
        }
    }
}

@Composable
fun Configs(profiles: List<UiProfile>, ranked: List<Subs.Ranked>, status: String,
            selected: UiProfile?,
            onSelect: (UiProfile) -> Unit, onAdd: (UiProfile) -> Unit,
            onScout: () -> Unit) {
    val ctx = LocalContext.current; val scope = rememberCoroutineScope()
    var input by remember { mutableStateOf("") }
    var msg by remember { mutableStateOf("") }
    var expandedSub by remember { mutableStateOf<String?>(null) }
    var scoutingSub by remember { mutableStateOf<String?>(null) }
    var subRanked by remember { mutableStateOf<Map<String, List<Subs.Ranked>>>(emptyMap()) }

    fun scoutSub(b: Subs.Builtin, connectBest: Boolean) {
        if (scoutingSub != null) return
        expandedSub = b.name; scoutingSub = b.name
        msg = "در حال تست ساب ${b.name} روی خط تو…"
        scope.launch(Dispatchers.IO) {
            val r = Subs.scoutOne(ctx, b)
            withContext(Dispatchers.Main) {
                subRanked = subRanked + (b.name to r)
                scoutingSub = null
                val best = r.firstOrNull { it.ms != null }
                msg = if (best == null)
                    "ساب ${b.name}: هیچ کانفیگی روی خط تو جواب نداد ❌"
                else "ساب ${b.name}: ${r.count { it.ms != null }} کانفیگ زنده، بهترین ${best.ms}ms"
                if (connectBest && best != null)
                    onSelect(UiProfile(best.name, best.link, CoreType.SING_BOX))
            }
        }
    }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item { Text("کانفیگ‌ها", fontSize = 24.sp, fontWeight = FontWeight.Bold) }
        item { Text(status, color = Muted, fontSize = 13.sp) }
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
        item {
            Text("کانفیگ رایگان (ساب‌های داخلی، رفرش ساعتی)", fontWeight = FontWeight.Bold)
            Text("روی هر ساب بزن تا فقط همان تست شود؛ روی هر کانفیگ بزن تا انتخاب و وصل شود.",
                color = Muted, fontSize = 12.sp)
        }
        items(Subs.builtins) { b ->
            val isScouting = scoutingSub == b.name
            val isExpanded = expandedSub == b.name
            val rows = subRanked[b.name].orEmpty()
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Card(shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = CardBg),
                    modifier = Modifier.fillMaxWidth()
                        .then(if (isExpanded)
                            Modifier.border(2.dp, Blue, RoundedCornerShape(20.dp))
                            else Modifier)
                        .clickable { scoutSub(b, connectBest = false) }) {
                    Row(Modifier.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(48.dp).clip(RoundedCornerShape(16.dp))
                            .background(Green), contentAlignment = Alignment.Center) {
                            Icon(Icons.Filled.CardGiftcard, null, tint = Color.White)
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(b.name, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                            Text(if (isScouting) "در حال تست…" else b.note,
                                color = if (isScouting) Teal else Muted, fontSize = 13.sp)
                        }
                        if (isScouting) CircularProgressIndicator(
                            Modifier.size(26.dp), color = Teal, strokeWidth = 3.dp)
                        else Icon(if (isExpanded) Icons.Filled.ExpandLess
                                  else Icons.Filled.ChevronLeft, null, tint = Muted)
                    }
                }
                Button(onClick = { scoutSub(b, connectBest = true) },
                    enabled = !isScouting,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = Blue)) {
                    Text(if (isScouting) "در حال تست ${b.name}…"
                         else "⚡ اتصال به بهترین این ساب (${b.name})")
                }
                if (isExpanded && !isScouting) {
                    if (rows.isEmpty())
                        Text("هنوز نتیجه‌ای نیست؛ دوباره روی ساب بزن.",
                            color = Muted, fontSize = 13.sp)
                    rows.take(20).forEach { r ->
                        RankedRow(r,
                            isSelected = selected?.raw == r.link,
                            isBest = r == rows.firstOrNull { it.ms != null },
                            onSelect = onSelect)
                    }
                }
            }
        }
        if (ranked.isNotEmpty()) {
            item { Text("نتیجه تست همه ساب‌ها روی خط تو", fontWeight = FontWeight.Bold) }
            items(ranked.take(30)) { r ->
                RankedRow(r, isSelected = selected?.raw == r.link,
                    isBest = r == ranked.firstOrNull { it.ms != null },
                    onSelect = onSelect)
            }
        }
        item { Text("کانفیگ‌های من — بزن تا انتخاب و وصل شود", fontWeight = FontWeight.Bold) }
        items(profiles) { p ->
            val isSelected = selected?.raw == p.raw && selected?.name == p.name
            Card(shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = CardBg),
                modifier = Modifier.fillMaxWidth()
                    .then(if (isSelected)
                        Modifier.border(2.dp, Teal, RoundedCornerShape(18.dp))
                        else Modifier)
                    .clickable { onSelect(p) }) {
                Row(Modifier.padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text("${flagOf(p.name)} ", fontSize = 22.sp)
                    Column(Modifier.weight(1f)) {
                        Text(p.name, fontWeight = FontWeight.Bold)
                        Text(p.core.fa + if (isSelected) " • انتخاب شد ✅" else "",
                            color = if (isSelected) Teal else Muted, fontSize = 12.sp)
                    }
                    if (isSelected) Icon(Icons.Filled.CheckCircle, null, tint = Teal)
                    Icon(Icons.Filled.ChevronLeft, null, tint = Muted)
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
        item {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("موتورها", fontSize = 26.sp, fontWeight = FontWeight.Bold)
                Text("موتور را انتخاب کن، دانلود کن، وصل شو", color = Muted, fontSize = 13.sp)
            }
        }
        item { Text("همه موتورها اینجان؛ سنگین‌ها ماژول قابل دانلودن تا APK پایه سبک بمونه. مجموع همه ماژول‌ها می‌تونه از ۱۵۰ مگ بگذره، خودت انتخاب می‌کنی کدوم رو بگیری.",
            color = Muted, fontSize = 13.sp) }
        if (msg.isNotEmpty()) item { Text(msg, color = Teal) }
        item { Text("ماژول‌های قابل دانلود", fontWeight = FontWeight.Bold) }
        items(Modules.catalog) { m ->
            val installed = remember(refresh) { Modules.installed(ctx, m) }
            Card(shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = CardBg), modifier = Modifier.fillMaxWidth()) {
                Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(48.dp).clip(RoundedCornerShape(16.dp))
                        .background(if (installed) Green else Blue),
                        contentAlignment = Alignment.Center) {
                        Icon(Icons.Filled.Extension, null, tint = Color.White)
                    }
                    Spacer(Modifier.width(12.dp))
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
                    else if (installed && m.id == "firefox") Button(onClick = {
                        msg = "در حال اتصال فایرفاکس… اگر وارد نشده باشی، آدرس داشبورد ورود را می‌دهم"
                        scope.launch(Dispatchers.IO) {
                            val r = ModuleCore.start(ctx, "firefox")
                            withContext(Dispatchers.Main) {
                                if (r.startsWith("SIGNIN:")) {
                                    msg = "اول با اکانت فایرفاکس خودت وارد شو، بعد دوباره «اتصال فایرفاکس» را بزن"
                                    ctx.startActivity(Intent(Intent.ACTION_VIEW,
                                        android.net.Uri.parse(r.removePrefix("SIGNIN:"))))
                                } else msg = r
                            }
                        }
                    }) { Text("اتصال فایرفاکس") }
                    else if (installed && m.id == "thefeed") Button(onClick = {
                        msg = "در حال روشن کردن thefeed…"
                        scope.launch(Dispatchers.IO) {
                            val r = ModuleCore.startFeed(ctx)
                            withContext(Dispatchers.Main) {
                                if (r.startsWith("FEED:")) {
                                    msg = "thefeed روشن شد ✅ کانفیگ عمومی را در صفحه‌اش انتخاب کن"
                                    ctx.startActivity(Intent(ctx, FeedActivity::class.java)
                                        .putExtra("port", r.removePrefix("FEED:").toIntOrNull() ?: 18080))
                                } else msg = r
                            }
                        }
                    }) { Text("باز کردن thefeed") }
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
        item { DnsSetup { msg = it } }
        item { Text("کاتالوگ کامل", fontWeight = FontWeight.Bold) }
        items(EngineCatalog.engines) { e ->
            Card(shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = CardBg), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp)) {
                    Row { Text(e.name, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        Text(e.status.fa, fontSize = 12.sp, color = Teal) }
                    Text(e.fa, color = Muted, fontSize = 13.sp)
                }
            }
        }
    }
}

/**
 * National-DNS setup: MasterDNS / VayDNS / dnstt (downloadable module)
 * and Slipstream (bundled). Honest: every one needs the user's own
 * delegated domain + server on UDP/53 — no free public server exists
 * in the app. Fields persist in prefs; keys stay on the phone.
 */
@Composable
fun DnsSetup(onMsg: (String) -> Unit) {
    val ctx = LocalContext.current; val scope = rememberCoroutineScope()
    val prefs = ctx.getSharedPreferences("joje", Context.MODE_PRIVATE)
    var engine by remember { mutableStateOf(prefs.getString("dns_engine", "masterdns") ?: "masterdns") }
    var domain by remember { mutableStateOf(prefs.getString("dns_domain", "") ?: "") }
    var key by remember { mutableStateOf(prefs.getString("dns_key", "") ?: "") }
    var resolver by remember { mutableStateOf(prefs.getString("dns_resolver", "8.8.8.8") ?: "8.8.8.8") }
    var busy by remember { mutableStateOf(false) }
    Card(shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = CardBg),
        modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("🌐 DNS ملی — برای قطع کامل اینترنت", fontWeight = FontWeight.Bold, fontSize = 17.sp)
            Text("این موتورها فقط با DNS وصل می‌شن، ولی سرور رایگان عمومی ندارن: " +
                "دامنه خودت باید با رکورد NS به سروری با IP عمومی و پورت UDP/53 وصل باشد " +
                "و پشتش پروکسی SOCKS5 اجرا شود. روی InstaBox/Botkeep نمی‌شود (IP عمومی ندارن). " +
                "سرعتشان کم است؛ آخرین راه‌اند، نه راه هر روز.",
                color = Muted, fontSize = 13.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("masterdns" to "MasterDNS", "vaydns" to "VayDNS",
                    "dnstt" to "dnstt", "slipstream" to "Slipstream").forEach { (id, label) ->
                    FilterChip(selected = engine == id, onClick = { engine = id },
                        label = { Text(label, fontSize = 12.sp) })
                }
            }
            OutlinedTextField(domain, { domain = it }, Modifier.fillMaxWidth(),
                label = { Text("دامنه تونل (مثل t.example.com)") }, singleLine = true)
            OutlinedTextField(key, { key = it }, Modifier.fillMaxWidth(),
                label = { Text(if (engine == "masterdns") "کلید رمز مشترک با سرور"
                               else if (engine == "slipstream") "کلید لازم نیست"
                               else "کلید عمومی سرور (۶۴ حرف hex)") },
                singleLine = true, enabled = engine != "slipstream")
            OutlinedTextField(resolver, { resolver = it }, Modifier.fillMaxWidth(),
                label = { Text(if (engine == "masterdns")
                    "رزولورها (با کاما جدا کن)" else "رزولور (مثل 8.8.8.8:53)") },
                singleLine = true)
            Button(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = {
                prefs.edit().putString("dns_engine", engine)
                    .putString("dns_domain", domain).putString("dns_key", key)
                    .putString("dns_resolver", resolver).apply()
                busy = true
                onMsg("در حال اتصال $engine… تونل DNS کنده، تا ۲ دقیقه صبر کن 🐢")
                scope.launch(Dispatchers.IO) {
                    val r = if (engine == "slipstream") {
                        SlipstreamCore.start(ctx, domain,
                            if (resolver.contains(":")) resolver else "$resolver:53")
                    } else {
                        val m = Modules.catalog.first { it.id == "dns" }
                        if (!Modules.installed(ctx, m))
                            "اول ماژول «DNS ملی» را از بالا دانلود کن (${m.sizeMb} مگ)"
                        else {
                            val workDir = File(ctx.filesDir, "dns").apply { mkdirs() }.absolutePath
                            val json = if (engine == "masterdns")
                                DnsConfig.masterDns(workDir, domain, key, 1, resolver)
                            else DnsConfig.vay(engine, domain, key,
                                if (resolver.contains(":")) resolver else "$resolver:53", "udp")
                            ModuleCore.start(ctx, "dns", json)
                        }
                    }
                    withContext(Dispatchers.Main) { busy = false; onMsg(r) }
                }
            }) { Text(if (busy) "در حال اتصال…" else "اتصال با $engine") }
            Text("راه‌اندازی سرور: MasterDnsVPN / vaydns-server / dnstt-server / " +
                "slipstream-server روی VPS خودت + رکورد NS دامنه به آن. " +
                "اتصال فقط وقتی «وصل شد» می‌گوید که ترافیک واقعی از تونل رد شده باشد.",
                color = Muted, fontSize = 12.sp)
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
        item { Text("ماژول فایرفاکس در تب موتورهاست؛ رمزت را اینجا نزن، ورود با اکانت خودت داخل داشبورد هسته انجام می‌شود.",
            color = Muted, fontSize = 13.sp) }
        item { Text("جوجه VPN نسخه ۱.۷.۰ — ساخته‌شده برای جوجه 🐣", color = Muted, fontSize = 12.sp) }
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
