package com.dustan.go

import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.util.Locale
import javax.net.ssl.SSLException

private val Ink = Color(0xFF22303F); private val Sub = Color(0xFF4A5D72)
private val Glass = Color(0x8CFFFFFF); private val Green = Color(0xFF15803D)
private val Amber = Color(0xFFB45309); private val Red = Color(0xFFC22F2F); private val Blue = Color(0xFF2563EB)
const val SITE = "https://dustan.lovable.app"
const val CONNECT_TEXT = "测一下能不能连上谷歌。连不上，去领取免费订阅，开启后再测。两个地址同时测，最多约 12 秒，可随时取消。"
const val HUAWEI_TEXT = """华为鸿蒙 4.x 及以下机型请勿直接安装三件套，装了也用不了。
1. 点下面「下载 GBox」（首选，无广告）或「下载 GSpace」（备选，有广告），下载后按提示安装。
2. 安装后打开 GBox，在里面添加 Play 商店等谷歌应用。
3. 在 GBox 里登录谷歌账号，建议使用不重要的小号，消息推送可能延迟。
鸿蒙 5.0 以上机型目前暂无稳定方案，建议使用其他品牌设备。
荣耀手机：打开设置 → 用户和账户，开启「Google Play 服务」开关，再回本页下载缺少的组件即可。"""

class MainActivity : ComponentActivity() {
    override fun onCreate(b: Bundle?) { super.onCreate(b); setContent { App() } }
    override fun onResume() { super.onResume(); Foreground.isForeground = true }
    override fun onPause() { Foreground.isForeground = false; super.onPause() }
}

/** PackageManager query; call on IO only, never during composition. */
fun installedInfo(ctx: Context, pkg: String): InstalledInfo? = try {
    val info = ctx.packageManager.getPackageInfo(pkg,
        PackageManager.GET_SIGNING_CERTIFICATES)
    InstalledInfo(info.versionName, info.applicationInfo?.enabled ?: true,
        currentCertHashes(info.signingInfo))
} catch (e: PackageManager.NameNotFoundException) { null }

/** Huawei (not Honor): home must warn and steer to GBox/GSpace, never to the three-piece set. */
fun isHuaweiDevice(): Boolean {
    val brand = Build.BRAND.orEmpty().lowercase(Locale.ROOT)
    val maker = Build.MANUFACTURER.orEmpty().lowercase(Locale.ROOT)
    if (brand.contains("honor") || maker.contains("honor")) return false
    return brand.contains("huawei") || maker.contains("huawei")
}

@Composable fun App(vm: AppViewModel = viewModel()) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val ctx = LocalContext.current
    var refresh by remember { mutableIntStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_RESUME) refresh++ }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }
    // Foreground periodic refresh: an external install finishing while the app stays
    // in front must flip cards to 已装好 without waiting for ON_RESUME / tab switch.
    LaunchedEffect(Unit) {
        while (true) {
            delay(5_000)
            if (Foreground.isForeground) refresh++
        }
    }
    val sdk = Build.VERSION.SDK_INT
    // PackageManager IPC runs on IO; composition only renders the last snapshot.
    var results by remember {
        mutableStateOf(COMPONENTS.map { it to (Status.UNVERIFIED to "检测中…") })
    }
    LaunchedEffect(refresh, vm.entries) {
        val entries = vm.entries
        results = withContext(Dispatchers.IO) {
            COMPONENTS.map { c -> c to evaluate(c.id, installedInfo(ctx, c.pkg), sdk,
                pickEntry(entries, c.id, sdk)?.version) }
        }
    }
    LaunchedEffect(results) {
        val okIds = results.filter { it.second.first == Status.OK }.map { it.first.id }.toSet()
        vm.onComponentsInstalledOk(okIds) // 已装好 clears ready/busy before any cleanup
        // Cleanup re-reads the busy/protected sets fresh before every delete,
        // so no stale snapshot is handed over here.
        withContext(Dispatchers.IO) { vm.cleanupStaleCaches(okIds) }
    }
    Box(Modifier.fillMaxSize().background(Brush.linearGradient(listOf(Color(0xFFDFE8F2), Color(0xFFC3D2E4), Color(0xFFAEBFD6))))) {
        Column(Modifier.fillMaxSize().padding(16.dp)) {
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                when (tab) {
                    0 -> Home(results.take(3), results.drop(3), vm, sdk)
                    else -> About(vm, refresh)
                }
            }
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(999.dp)).background(Glass).padding(6.dp),
                horizontalArrangement = Arrangement.SpaceAround) {
                listOf("首页", "关于").forEachIndexed { i, t ->
                    val label = if (i == 1 && vm.updateInfo != null) "$t ●" else t
                    Box(Modifier.heightIn(min = 44.dp).clip(RoundedCornerShape(999.dp))
                        .background(if (tab == i) Color.White else Color.Transparent)
                        .semantics { selected = tab == i }
                        .clickable(role = Role.Tab) { tab = i }
                        .padding(horizontal = 22.dp, vertical = 7.dp),
                        contentAlignment = Alignment.Center) {
                        Text(label, fontSize = 13.sp,
                            fontWeight = if (tab == i) FontWeight.Bold else FontWeight.Normal,
                            color = if (i == 1 && vm.updateInfo != null && tab != i) Red
                                    else if (tab == i) Ink else Sub)
                    }
                }
            }
        }
    }
    if (vm.showUpdateDialog) {
        val info = vm.updateInfo
        AlertDialog(
            onDismissRequest = { vm.dismissUpdateDialog(false) },
            title = { Text("有新版本 ${info?.version ?: ""}") },
            text = { Text("当前版本 ${BuildConfig.VERSION_NAME}，新版可在应用内直接下载安装。") },
            confirmButton = {
                TextButton(onClick = { tab = 1; vm.startSelfUpdate() },
                    enabled = !vm.updateBusy,
                    modifier = Modifier.heightIn(min = 44.dp)) {
                    Text(if (vm.updateChecking) "检查中…" else "立即更新") }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = { vm.dismissUpdateDialog(false) },
                        modifier = Modifier.heightIn(min = 44.dp)) { Text("稍后提示") }
                    TextButton(onClick = { vm.dismissUpdateDialog(true) },
                        modifier = Modifier.heightIn(min = 44.dp)) { Text("不再提示") }
                }
            })
    }
}

@Composable fun Title(title: String, sub: String) {
    Text(title, fontSize = 27.sp, fontFamily = FontFamily.Serif, fontWeight = FontWeight.Bold, color = Ink)
    Text(sub, fontSize = 13.sp, color = Sub, modifier = Modifier.padding(vertical = 6.dp))
}
@Composable fun Card(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().padding(bottom = 10.dp).clip(RoundedCornerShape(18.dp))
        .background(Glass).padding(14.dp), content = content)
}
@Composable fun PillBtn(text: String, enabled: Boolean = true, onClick: () -> Unit) {
    Box(Modifier.heightIn(min = 44.dp).clip(RoundedCornerShape(999.dp))
        .background(if (enabled) Color(0xFFF4F8FC) else Color(0x66F4F8FC))
        .then(if (enabled) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
        .padding(horizontal = 16.dp, vertical = 10.dp), contentAlignment = Alignment.Center) {
        Text(text, fontSize = 13.sp, fontWeight = FontWeight.Bold, color = if (enabled) Ink else Sub)
    }
}
@Composable fun LinkText(text: String, onClick: () -> Unit) {
    Box(Modifier.heightIn(min = 44.dp).clickable(role = Role.Button, onClick = onClick)
        .padding(vertical = 4.dp), contentAlignment = Alignment.CenterStart) {
        Text(text, fontSize = 13.sp, color = Blue, textDecoration = TextDecoration.Underline)
    }
}
@Composable fun ListRow(title: String, subtitle: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(bottom = 10.dp)
        .clip(RoundedCornerShape(18.dp))
        .background(Glass).clickable(role = Role.Button, onClick = onClick).padding(14.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.Bold, color = Ink)
            Text(subtitle, fontSize = 12.sp, color = Sub)
        }
        Text("›", fontSize = 20.sp, color = Sub)
    }
}
fun statusColor(s: Status) = when (s) {
    Status.OK -> Green; Status.OUTDATED, Status.MISMATCH, Status.UNKNOWN, Status.UNVERIFIED -> Amber
    Status.MISSING, Status.DISABLED -> Red }

fun sizeText(bytes: Long): String = when {
    bytes >= 1024L * 1024 -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024))
    bytes >= 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
    else -> "$bytes B"
}

/** Download-button + status-line block shared by home cards and the Huawei dialog. */
@Composable fun ComponentDownload(c: ComponentDef, st: Pair<Status, String>, vm: AppViewModel,
                                sdk: Int, huaweiBlocked: Boolean = false,
                                downloadLabel: String? = null) {
    val dl = vm.downloads[c.id] ?: DlState()
    val entry = pickEntry(vm.entries, c.id, sdk)
    val installedOk = st.first == Status.OK
    LaunchedEffect(dl.msg, dl.busy, dl.readyApk) {
        if (dl.msg.isNotEmpty() && !dl.busy && dl.readyApk == null && !dl.installOpened) {
            delay(10_000); vm.clearDownloadMsg(c.id, dl.msg)
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically) {
        Text(c.name, fontWeight = FontWeight.Bold, color = Ink, modifier = Modifier.weight(1f))
        when {
            // 已装好 beats ready/busy: never offer 继续安装 over a good install.
            installedOk -> Text("✓ 已装好", color = Green,
                fontWeight = FontWeight.Bold, fontSize = 13.sp)
            dl.busy -> PillBtn("取消下载") { vm.cancelDownload(c.id) }
            huaweiBlocked -> Text("华为机型不适用", color = Amber,
                fontWeight = FontWeight.Bold, fontSize = 13.sp)
            dl.readyApk != null -> PillBtn("继续安装") { vm.installReady(c.id) }
            shouldShowDownload(st.first) -> PillBtn(
                downloadLabel ?: if (st.first == Status.MISSING) "下载" else "更新",
                enabled = vm.configState != ConfigState.LOADING) {
                when (vm.configState) {
                    ConfigState.FAILED -> vm.loadConfig()
                    ConfigState.LOADING -> {}
                    ConfigState.OK ->
                        if (entry == null || entry.chunks.isEmpty())
                            vm.setDownloadMsg(c.id, "安装包清单还没更新好，请稍后再试。")
                        else vm.startDownload(entry)
                }
            }
            else -> Text(st.second, color = statusColor(st.first),
                fontWeight = FontWeight.Bold, fontSize = 13.sp)
        }
    }
    Text(c.desc, fontSize = 12.sp, color = Sub)
    // Status copy must match the button actually shown.
    if (!installedOk && st.first != Status.DISABLED) {
        val suffix = when {
            huaweiBlocked -> " · 华为机型请走下方 GBox 方案，不要直接装"
            !shouldShowDownload(st.first) -> ""
            vm.configState == ConfigState.LOADING -> " · 清单读取中"
            vm.configState == ConfigState.FAILED -> " · 清单读取失败，点按钮重试"
            entry == null || entry.chunks.isEmpty() -> " · 清单还没更新好"
            else -> " · 可直接下载 · ${sizeText(entry.size)}"
        }
        Text(st.second + suffix, fontSize = 12.sp, color = statusColor(st.first))
    }
    if (st.first == Status.DISABLED)
        Text("已停用不用重新下载，请到手机「设置 → 应用」里找到它并开启。",
            fontSize = 12.sp, color = Sub)
    if (!installedOk && !huaweiBlocked && dl.installOpened)
        Text("如果刚才安装没成功（提示签名冲突或版本过低），请先卸载旧版再点下载安装。",
            fontSize = 12.sp, color = Amber)
    // Stale messages disappear once installed OK; busy/ready messages stay relevant.
    // Huawei-blocked cards never show a ready/继续安装 message that contradicts
    // the 华为机型不适用 button state.
    if (!installedOk && huaweiBlocked && !dl.busy && dl.readyApk != null)
        Text("华为机型不适用，请走下方 GBox 方案，不要直接装。", fontSize = 12.sp, color = Amber)
    else if (!installedOk && dl.msg.isNotEmpty() && !(huaweiBlocked && !dl.busy))
        Text(dl.msg, fontSize = 12.sp, color = Sub)
    if (!installedOk && dl.busy) {
        Spacer(Modifier.height(8.dp))
        LinearProgressIndicator(progress = { dl.fraction }, modifier = Modifier.fillMaxWidth())
    }
    if (!installedOk && !huaweiBlocked && !dl.busy && dl.readyApk == null &&
        vm.configState == ConfigState.FAILED && shouldShowDownload(st.first))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("清单读取失败", fontSize = 13.sp, color = Red)
            Spacer(Modifier.width(10.dp))
            PillBtn("重试") { vm.loadConfig() }
        }
    if (!installedOk && !huaweiBlocked && !dl.busy && dl.readyApk == null &&
        vm.configState == ConfigState.LOADING && shouldShowDownload(st.first))
        Text("清单正在读取", fontSize = 13.sp, color = Sub)
}

@Composable fun Home(results: List<Pair<ComponentDef, Pair<Status, String>>>,
                  huaweiResults: List<Pair<ComponentDef, Pair<Status, String>>>,
                  vm: AppViewModel, sdk: Int) {
    val ctx = LocalContext.current
    var msg by rememberSaveable { mutableStateOf("") }
    var showHuawei by rememberSaveable { mutableStateOf(false) } // survives rotation
    val huawei = remember { isHuaweiDevice() }
    LaunchedEffect(msg) { if (msg.isNotEmpty()) { delay(8_000); msg = "" } } // no stale msg
    Title("谷歌框架", if (huawei) "检测到华为手机，请走 GBox 方案，不要直接装三件套"
                     else "三件套直链下载，点下载即可安装")
    if (huawei)
        Card {
            Text("华为鸿蒙机型直接安装三件套装了也用不了，请用 GBox（首选）或 GSpace（备选）。荣耀手机除外，按下方方案里的说明开启 Google Play 服务开关即可。",
                fontSize = 13.sp, color = Amber)
            Spacer(Modifier.height(8.dp))
            PillBtn("打开华为鸿蒙系统方案") { showHuawei = true }
        }
    if (androidRelease(sdk) == 0)
        Card { Text("当前安卓版本暂未适配，服务框架包还没跟上，请稍后再试。", fontSize = 13.sp, color = Amber) }
    results.forEach { (c, st) ->
        Card { ComponentDownload(c, st, vm, sdk, huaweiBlocked = huawei) }
    }
    ConnectTest()
    Card {
        Text("谷歌账号", fontWeight = FontWeight.Bold, color = Ink)
        Text("没有账号，先到谷歌官网注册。注册困难、收不到验证码，可进入专页搜 Gmail，所有谷歌产品通用，需付费。购买后绑定自己的手机和邮箱即可永久使用。",
            fontSize = 13.sp, color = Sub)
        Row {
            LinkText("注册谷歌账号") { msg = openUrl(ctx, "https://accounts.google.com/signup") ?: "" }
            Spacer(Modifier.width(18.dp))
            LinkText("海外账号专页") { msg = openUrl(ctx, "https://dustan.id666.me") ?: "" }
        }
    }
    if (msg.isNotEmpty()) Card { Text(msg, fontSize = 13.sp, color = Red) }
    // Huawei: the netdisk three-piece entry is blocked too — guiding a Huawei
    // user to netdisk-install the three-piece set is the same dead end the
    // blocked cards avoid. Only the GBox scheme entry below remains.
    if (!huawei) Box(Modifier.heightIn(min = 44.dp).clickable(role = Role.Button) {
            msg = openUrl(ctx, "https://wwwa.qyshare.com/s/c1rwbr") ?: "" }
        .padding(vertical = 4.dp), contentAlignment = Alignment.CenterStart) {
        Text(buildAnnotatedString {
            append("三件套如不能正常点击下载更新，请到")
            withStyle(SpanStyle(color = Blue, textDecoration = TextDecoration.Underline)) { append("网盘下载") }
            append("并按顺序安装。")
        }, fontSize = 12.sp, color = Sub)
    }
    Box(Modifier.heightIn(min = 44.dp).clickable(role = Role.Button) { showHuawei = true }
        .padding(vertical = 4.dp), contentAlignment = Alignment.CenterStart) {
        Text("华为鸿蒙系统方案", fontSize = 12.sp, color = Blue)
    }
    if (showHuawei) {
        AlertDialog(
            onDismissRequest = { showHuawei = false },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(HUAWEI_TEXT, fontSize = 13.sp, color = Ink)
                    Spacer(Modifier.height(10.dp))
                    huaweiResults.forEach { (c, st) -> HuaweiDownload(c, st, vm, sdk) }
                }
            },
            confirmButton = {
                TextButton(onClick = { showHuawei = false },
                    modifier = Modifier.heightIn(min = 44.dp)) { Text("知道了") }
            })
    }
}

/** One direct-download row inside the Huawei dialog; reuses the same download state as home cards. */
@Composable fun HuaweiDownload(c: ComponentDef, st: Pair<Status, String>, vm: AppViewModel, sdk: Int) {
    val entry = pickEntry(vm.entries, c.id, sdk)
    val label = if (c.id == "gbox") "GBox" else "GSpace"
    Column(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
        if (entry != null)
            Text("$label · ${entry.version} · ${sizeText(entry.size)}",
                fontSize = 12.sp, color = Sub)
        ComponentDownload(c, st, vm, sdk,
            downloadLabel = if (st.first == Status.MISSING) "下载 $label" else "更新 $label")
    }
}

@Composable fun ConnectTest() {
    val ctx = LocalContext.current
    var msg by rememberSaveable { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var linkMsg by rememberSaveable { mutableStateOf("") }
    var gen by remember { mutableIntStateOf(0) } // stale results never overwrite newer state
    val jobState = remember { mutableStateOf<Job?>(null) }
    val trackerState = remember { mutableStateOf<ConnTracker<HttpURLConnection>?>(null) }
    var job by jobState
    var tracker by trackerState
    val scope = rememberCoroutineScope()
    LaunchedEffect(linkMsg) { if (linkMsg.isNotEmpty()) { delay(8_000); linkMsg = "" } }
    DisposableEffect(Unit) { // network change clears stale result and stops the old test
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
        val cb = object : ConnectivityManager.NetworkCallback() {
            // Callbacks arrive on ConnectivityThread; Compose state writes go to main.
            override fun onAvailable(network: Network) { mainHandler.post { stopStale() } }
            override fun onLost(network: Network) { mainHandler.post { stopStale() } }
            private fun stopStale() {
                gen++; msg = ""; busy = false
                job?.cancel(); job = null
                val t = tracker; tracker = null
                if (t != null) Thread { t.closeAndDisconnectAll() }.start()
            }
        }
        runCatching { cm?.registerDefaultNetworkCallback(cb) }
        onDispose {
            runCatching { cm?.unregisterNetworkCallback(cb) }
            // Leaving the page stops the probe: cancel + disconnect, never
            // leave a socket lingering until its timeout.
            jobState.value?.cancel(); jobState.value = null
            val t = trackerState.value; trackerState.value = null
            if (t != null) Thread { t.closeAndDisconnectAll() }.start()
        }
    }
    Card {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically) {
            Text("连通测试", fontWeight = FontWeight.Bold, color = Ink)
            PillBtn(if (busy) "取消测试" else "开始测试") {
                if (busy) {
                    gen++ // invalidate the running test's result
                    val t = tracker; tracker = null
                    if (t != null) scope.launch(Dispatchers.IO) { t.closeAndDisconnectAll() }
                    job?.cancel(); job = null; busy = false; msg = "已取消测试。"
                } else {
                    busy = true; msg = ""
                    val myGen = ++gen
                    val t = ConnTracker<HttpURLConnection> { it.disconnect() }
                    tracker = t
                    job = scope.launch {
                        val r = try { testGoogle(t) }
                                catch (e: CancellationException) { null }
                        if (myGen == gen) { if (r != null) msg = r; busy = false }
                    }
                }
            }
        }
        Text(CONNECT_TEXT, fontSize = 12.sp, color = Sub)
        if (msg.isNotEmpty()) Text(msg, fontSize = 13.sp, fontWeight = FontWeight.Bold,
            color = if (msg.startsWith("测速通过")) Green else Red)
        LinkText("领取免费订阅") { linkMsg = openUrl(ctx, "$SITE/accelerate") ?: "" }
        if (linkMsg.isNotEmpty()) Text(linkMsg, fontSize = 12.sp, color = Red)
    }
}

private fun probe(url: String, tracker: ConnTracker<HttpURLConnection>): Int {
    val c = URL(url).openConnection() as HttpURLConnection
    if (!tracker.register(c)) { c.disconnect(); throw CancellationException("cancelled") }
    try {
        // 6s connect + 6s read per probe, both probes in parallel: ~12s worst case,
        // which is what CONNECT_TEXT promises.
        c.connectTimeout = 6000; c.readTimeout = 6000; c.instanceFollowRedirects = false
        c.setRequestProperty("User-Agent", UA)
        val code = c.responseCode
        if (!playProbeOk(code)) throw IllegalStateException("HTTP $code") // measured 204, see report
        return code
    } finally { c.disconnect(); tracker.unregister(c) }
}

/** Both google.com and a Play domain must answer before claiming Play can open. Parallel, ~12s cap. */
suspend fun testGoogle(tracker: ConnTracker<HttpURLConnection>): String {
    val t0 = System.currentTimeMillis()
    return try {
        coroutineScope {
            val a = async(Dispatchers.IO) { probe("https://www.google.com/generate_204", tracker) }
            val b = async(Dispatchers.IO) { probe("https://play.googleapis.com/generate_204", tracker) }
            try { a.await(); b.await() } catch (e: Exception) {
                Thread { tracker.closeAndDisconnectAll() }.start(); throw e
            }
        }
        "测速通过（${System.currentTimeMillis() - t0} 毫秒），可以打开谷歌。"
    } catch (e: CancellationException) { throw e }
    catch (e: UnknownHostException) { connectError("dns") }
    catch (e: SocketTimeoutException) { connectError("timeout") }
    catch (e: SSLException) { connectError("ssl") }
    catch (e: Exception) { connectError("other") }
}

@Composable fun About(vm: AppViewModel, refresh: Int) {
    val ctx = LocalContext.current
    var msg by rememberSaveable { mutableStateOf("") }
    var showApps by rememberSaveable { mutableStateOf(false) } // survives rotation
    var appMsg by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(msg) { if (msg.isNotEmpty()) { delay(8_000); msg = "" } }
    LaunchedEffect(appMsg) { if (appMsg.isNotEmpty()) { delay(8_000); appMsg = "" } }
    LaunchedEffect(vm.updateMsg, vm.updateBusy, vm.updateReadyApk) {
        if (vm.updateMsg.isNotEmpty() && !vm.updateBusy && vm.updateReadyApk == null) {
            delay(10_000); vm.clearUpdateMsg(vm.updateMsg)
        }
    }
    // Installer may only pop while this dialog is open; closing it must not leave a
    // surprise installer behind — About shows an external hint instead (below).
    LaunchedEffect(showApps) { vm.onOpenAppsDialogVisibility(showApps); if (showApps) vm.resolveOpenAppVersions() }
    DisposableEffect(Unit) { onDispose { vm.onOpenAppsDialogVisibility(false) } }
    // Periodic/resume refresh also re-checks sibling installs on IO: 已装好 clears ready.
    LaunchedEffect(refresh, showApps) {
        val installed = withContext(Dispatchers.IO) {
            // Signed installs only: a fake same-package build never clears a download.
            OPEN_APPS.map { app ->
                val info = installedInfo(ctx, app.pkg)
                app to info?.version?.takeIf {
                    verifyOpenApp(app, app.pkg, info.certSha256) }
            }
        }
        installed.forEach { (app, v) -> vm.onOpenAppInstalled(app, v) }
    }
    val openAppHint = OPEN_APPS.firstNotNullOfOrNull { app ->
        val dl = vm.downloads[vm.openAppKey(app)]
        when {
            dl?.readyApk != null -> "${app.name} 已下载好，点开安装"
            dl?.busy == true -> "${app.name} 正在下载…"
            dl?.installOpened == true -> "${app.name} 已打开系统安装"
            else -> null
        }
    }
    Column(Modifier.fillMaxWidth().padding(top = 48.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(84.dp).clip(RoundedCornerShape(20.dp)).background(Color(0xFF14181F)),
            contentAlignment = Alignment.Center) {
            Image(painterResource(R.drawable.ic_launcher_foreground), contentDescription = "DustGo 图标",
                modifier = Modifier.size(84.dp))
        }
        Spacer(Modifier.height(14.dp))
        Text("DustGo", fontSize = 27.sp, fontFamily = FontFamily.Serif, fontWeight = FontWeight.Bold, color = Ink)
        Spacer(Modifier.height(6.dp))
        Text("谷歌框架助手\n检测、下载、更新谷歌三件套，附免费订阅领取入口。",
            fontSize = 13.sp, color = Sub, textAlign = TextAlign.Center)
        Spacer(Modifier.height(20.dp))
        // 问题反馈放关于页最上面，图标介绍之后第一个入口。
        ListRow("问题反馈", "遇到问题到互助专区发帖反馈") { msg = openUrl(ctx, FEEDBACK_URL) ?: "" }
        if (msg.isNotEmpty()) Text(msg, fontSize = 13.sp, color = Red, textAlign = TextAlign.Center)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("版本 ${BuildConfig.VERSION_NAME}", fontSize = 13.sp, color = Sub)
            Spacer(Modifier.width(14.dp))
            // 检查更新 only checks (and always refreshes); downloading is the button below.
            Box(Modifier.heightIn(min = 44.dp)
                .then(if (!vm.updateBusy) Modifier.clickable(role = Role.Button) {
                    vm.checkUpdate() } else Modifier)
                .padding(vertical = 4.dp), contentAlignment = Alignment.Center) {
                Text(if (vm.updateChecking) "检查中…" else "检查更新", fontSize = 13.sp,
                    color = if (vm.updateBusy) Sub else Blue, fontWeight = FontWeight.Bold)
            }
        }
        vm.updateInfo?.let {
            Text("● 有新版本 ${it.version}", color = Red, fontWeight = FontWeight.Bold, fontSize = 13.sp)
        }
        if (vm.updateMsg.isNotEmpty())
            Text(vm.updateMsg, fontSize = 13.sp, color = Sub, textAlign = TextAlign.Center)
        if (vm.updateChecking) {
            Spacer(Modifier.height(10.dp))
            LinearProgressIndicator(Modifier.fillMaxWidth(0.7f))
        } else if (vm.updateDownloading) {
            Spacer(Modifier.height(10.dp))
            if (vm.updateFraction > 0f)
                LinearProgressIndicator(progress = { vm.updateFraction }, modifier = Modifier.fillMaxWidth(0.7f))
            else
                LinearProgressIndicator(Modifier.fillMaxWidth(0.7f))
        }
        if (vm.updateInfo != null && !vm.updateBusy && vm.updateReadyApk == null) {
            Spacer(Modifier.height(12.dp))
            PillBtn("立即更新到 ${vm.updateInfo!!.version}") { vm.startSelfUpdate() }
        }
        if (vm.updateDownloading || vm.updateInstalling) {
            Spacer(Modifier.height(12.dp))
            PillBtn(if (vm.updateInstalling) "取消校验" else "取消下载") { vm.cancelSelfUpdate() }
        }
        if (vm.updateReadyApk != null && !vm.updateBusy) {
            Spacer(Modifier.height(12.dp))
            PillBtn("继续安装") { vm.installUpdateReady() }
        }
        Spacer(Modifier.height(18.dp))
        Card {
            Text("开源项目", fontWeight = FontWeight.Bold, color = Ink)
            Text("DustGo 是开源软件，源代码公开在 GitHub，任何人都可以查看、学习和改进。我们的开源应用 DustOra、DustSkip、DustSpeak 也在下方，可直接下载。",
                fontSize = 12.sp, color = Sub)
            Row(Modifier.padding(top = 8.dp)) {
                PillBtn("GitHub 源代码") { msg = openUrl(ctx, "https://github.com/15482105zl-wq/DustGo") ?: "" }
                Spacer(Modifier.width(10.dp))
                PillBtn("开源许可证") { msg = openUrl(ctx, "https://github.com/15482105zl-wq/DustGo/blob/main/LICENSE") ?: "" }
            }
            Text("许可证：Apache License 2.0", fontSize = 12.sp, color = Sub)
        }
        ListRow("我们的开源应用",
            openAppHint ?: "DustOra · DustSkip · DustSpeak 免费开源") { appMsg = ""; showApps = true }
        if (openAppHint != null && !showApps)
            Text(openAppHint, fontSize = 13.sp, color = Amber, fontWeight = FontWeight.Bold)
        ListRow("官方网站", "dustan.lovable.app") { msg = openUrl(ctx, SITE) ?: "" }
    }
    if (showApps) {
        AlertDialog(
            onDismissRequest = { showApps = false; appMsg = "" },
            title = {
                Column {
                    Text("我们的开源应用")
                    if (appMsg.isNotEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        Text(appMsg, fontSize = 13.sp, color = Red)
                    }
                }
            },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("源代码在 GitHub 公开，无广告、无内购，不收集、不上传个人数据。",
                        fontSize = 13.sp, color = Sub)
                    OPEN_APPS.forEach { app ->
                        Spacer(Modifier.height(12.dp))
                        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp))
                            .background(Glass).padding(14.dp)) {
                            val dl = vm.downloads[vm.openAppKey(app)] ?: DlState()
                            // DustOra dialog style: name + version/size,
                            // long introduction, download / source below.
                            // Pinned fallback values show until the dynamic
                            // resolution answers, fallback note included.
                            Text(openAppTitle(app.name,
                                dl.targetVersion.ifBlank { app.version },
                                if (dl.targetSize > 0L) dl.targetSize else app.size),
                                fontWeight = FontWeight.Bold, color = Ink)
                            if (dl.note.isNotEmpty()) {
                                Spacer(Modifier.height(6.dp))
                                Text(dl.note, fontSize = 13.sp, color = Red)
                            }
                            Spacer(Modifier.height(6.dp))
                            Text(app.desc, fontSize = 13.sp, color = Sub)
                            if (dl.busy) {
                                Spacer(Modifier.height(10.dp))
                                if (dl.fraction > 0f) {
                                    LinearProgressIndicator(progress = { dl.fraction },
                                        modifier = Modifier.fillMaxWidth())
                                    Spacer(Modifier.height(4.dp))
                                    Text("下载中 ${(dl.fraction.coerceIn(0f, 1f) * 100).toInt()}%",
                                        fontSize = 13.sp, color = Sub)
                                } else LinearProgressIndicator(Modifier.fillMaxWidth())
                            }
                            val otherBusy = vm.busyOpenAppIds().any { it != app.id }
                            Row(Modifier.fillMaxWidth().padding(top = 6.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                when {
                                    dl.busy -> TextButton(
                                        onClick = { vm.cancelOpenAppDownload(app) },
                                        modifier = Modifier.heightIn(min = 44.dp)) {
                                        Text("取消下载") }
                                    dl.readyApk != null -> {
                                        TextButton(onClick = {
                                            vm.installReady(vm.openAppKey(app)) },
                                            enabled = !otherBusy,
                                            modifier = Modifier.heightIn(min = 44.dp)) {
                                            Text("安装") }
                                        TextButton(onClick = { vm.redownloadOpenApp(app) },
                                            enabled = !otherBusy,
                                            modifier = Modifier.heightIn(min = 44.dp)) {
                                            Text("重新下载") }
                                    }
                                    else -> TextButton(onClick = {
                                        appMsg = ""; vm.startOpenAppDownload(app) },
                                        enabled = !otherBusy,
                                        modifier = Modifier.heightIn(min = 44.dp)) {
                                        Text("下载") }
                                }
                                TextButton(onClick = {
                                    appMsg = openUrl(ctx, app.sourceUrl) ?: "" },
                                    modifier = Modifier.heightIn(min = 44.dp)) {
                                    Text("查看源码") }
                            }
                            val shownMsg = dl.msg.removePrefix(dl.note)
                            if (shownMsg.isNotEmpty()) {
                                Spacer(Modifier.height(6.dp))
                                Text(shownMsg, fontSize = 12.sp,
                                    color = if (dl.busy || dl.installOpened || dl.cancelled || dl.readyApk != null) Sub else Red)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showApps = false; appMsg = "" },
                    modifier = Modifier.heightIn(min = 44.dp)) { Text("关闭") }
            })
    }
}
