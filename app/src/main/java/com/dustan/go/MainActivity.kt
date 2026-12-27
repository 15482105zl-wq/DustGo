package com.dustan.go

import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.util.Calendar
import javax.net.ssl.SSLException

private val Ink = Color(0xFF22303F); private val Sub = Color(0xFF4A5D72)
private val Glass = Color(0x8CFFFFFF); private val Green = Color(0xFF15803D)
private val Amber = Color(0xFFB45309); private val Red = Color(0xFFC22F2F); private val Blue = Color(0xFF2563EB)
const val SITE = "https://dustan.lovable.app"
const val CONNECT_TEXT = "测速通过，说明当前网络可以连上谷歌，Play 商店等谷歌应用就能正常打开使用；测速不通过，请先确认加速已经开启、节点已经选好，再重新测试。"

class MainActivity : ComponentActivity() {
    override fun onCreate(b: Bundle?) { super.onCreate(b); setContent { App() } }
    override fun onResume() { super.onResume(); Foreground.isForeground = true }
    override fun onPause() { Foreground.isForeground = false; super.onPause() }
}

fun installedInfo(ctx: Context, pkg: String): InstalledInfo? = try {
    val info = ctx.packageManager.getPackageInfo(pkg, 0)
    InstalledInfo(info.versionName, info.applicationInfo?.enabled ?: true)
} catch (e: PackageManager.NameNotFoundException) { null }

@Composable fun App(vm: AppViewModel = viewModel()) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val ctx = LocalContext.current
    var refresh by remember { mutableIntStateOf(0) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_RESUME) { refresh++; now = System.currentTimeMillis() } }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }
    val sdk = Build.VERSION.SDK_INT
    val brand = brandOf(Build.MANUFACTURER, Build.BRAND)
    val huaweiLike = brand == Brand.HUAWEI
    val shown = if (huaweiLike) listOf(COMPONENTS[3]) else COMPONENTS.take(3)
    val results = remember(refresh, vm.entries, tab) {
        shown.map { c -> c to evaluate(c.id, installedInfo(ctx, c.pkg), sdk,
            pickEntry(vm.entries, c.id, sdk)?.version) }
    }
    LaunchedEffect(results) {
        withContext(Dispatchers.IO) {
            cleanupInstalledCaches(ctx.cacheDir,
                results.filter { it.second.first == Status.OK }.map { it.first.id }.toSet(), vm.busyIds())
        }
    }
    Box(Modifier.fillMaxSize().background(Brush.linearGradient(listOf(Color(0xFFDFE8F2), Color(0xFFC3D2E4), Color(0xFFAEBFD6))))) {
        Column(Modifier.fillMaxSize().padding(16.dp)) {
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                when (tab) {
                    0 -> Home(results, huaweiLike, vm) { tab = 1 }
                    1 -> Guide(results, huaweiLike, vm, sdk) { refresh++ }
                    2 -> FreeSub(now)
                    else -> Mine(vm)
                }
            }
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(999.dp)).background(Glass).padding(6.dp),
                horizontalArrangement = Arrangement.SpaceAround) {
                listOf("首页", "谷歌框架", "免费订阅", "我的").forEachIndexed { i, t ->
                    Text(t, fontSize = 13.sp, fontWeight = if (tab == i) FontWeight.Bold else FontWeight.Normal,
                        color = if (tab == i) Ink else Sub,
                        modifier = Modifier.clip(RoundedCornerShape(999.dp))
                            .background(if (tab == i) Color.White else Color.Transparent)
                            .semantics { selected = tab == i }
                            .clickable(role = Role.Tab) { tab = i }.padding(horizontal = 14.dp, vertical = 7.dp))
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
            confirmButton = { TextButton(onClick = { tab = 3; vm.startSelfUpdate() }) { Text("立即更新") } },
            dismissButton = {
                Row {
                    TextButton(onClick = { vm.dismissUpdateDialog(false) }) { Text("稍后提示") }
                    TextButton(onClick = { vm.dismissUpdateDialog(true) }) { Text("不再提示") }
                }
            })
    }
}

@Composable fun Title(tag: String, title: String, sub: String) {
    Text(tag, fontSize = 11.sp, color = Sub, letterSpacing = 2.sp)
    Text(title, fontSize = 27.sp, fontFamily = FontFamily.Serif, fontWeight = FontWeight.Bold, color = Ink)
    Text(sub, fontSize = 13.sp, color = Sub, modifier = Modifier.padding(vertical = 6.dp))
}
@Composable fun Card(onClick: (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    var m = Modifier.fillMaxWidth().padding(bottom = 10.dp).clip(RoundedCornerShape(18.dp)).background(Glass)
    if (onClick != null) m = m.clickable(role = Role.Button, onClick = onClick)
    Column(m.padding(14.dp), content = content)
}
@Composable fun MainBtn(text: String, enabled: Boolean = true, onClick: () -> Unit) {
    Button(onClick, Modifier.fillMaxWidth(), enabled = enabled, shape = RoundedCornerShape(999.dp),
        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFF4F8FC), contentColor = Ink)) {
        Text(text, fontWeight = FontWeight.Bold) }
}
fun statusColor(s: Status) = when (s) {
    Status.OK -> Green; Status.OUTDATED, Status.MISMATCH, Status.UNKNOWN, Status.UNVERIFIED -> Amber
    Status.MISSING, Status.DISABLED -> Red }

@Composable fun ConfigNotice(vm: AppViewModel) {
    when (vm.configState) {
        ConfigState.LOADING -> Card { Text("正在读取安装包清单…", fontSize = 13.sp, color = Sub) }
        ConfigState.FAILED -> Card {
            Text("安装包清单读取失败，暂时无法比对版本和下载。", fontSize = 13.sp, color = Red)
            Spacer(Modifier.height(6.dp)); MainBtn("重试") { vm.loadConfig() } }
        ConfigState.OK -> {}
    }
}

@Composable fun Home(results: List<Pair<ComponentDef, Pair<Status, String>>>, huaweiLike: Boolean,
                  vm: AppViewModel, go: () -> Unit) {
    val rel = androidRelease(Build.VERSION.SDK_INT)
    Title("首页 · 只检测", "DustGo",
        "谷歌框架装没装对，一眼看清。本机安卓 ${if (rel == 0) "版本暂未适配" else rel.toString()}。")
    ConfigNotice(vm)
    results.forEach { (c, r) ->
        Card {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(c.name, fontWeight = FontWeight.Bold, color = Ink, modifier = Modifier.weight(1f))
                Text(r.second, color = statusColor(r.first), fontWeight = FontWeight.Bold, fontSize = 13.sp,
                    modifier = Modifier.weight(1f))
            }
            Text(c.desc, fontSize = 12.sp, color = Sub)
            if (r.first == Status.DISABLED)
                Text("请到手机「设置 → 应用」里找到它并开启。", fontSize = 12.sp, color = Sub)
        }
    }
    Card { Text("检测结果", fontWeight = FontWeight.Bold, color = Ink)
        Text(summary(results.map { it.second.first }, huaweiLike), fontSize = 13.sp, color = Sub) }
    MainBtn("去补齐缺的", onClick = go)
}

@Composable fun Guide(results: List<Pair<ComponentDef, Pair<Status, String>>>, huaweiLike: Boolean,
                   vm: AppViewModel, sdk: Int, onRecheck: () -> Unit) {
    val brand = brandOf(Build.MANUFACTURER, Build.BRAND)
    Title("谷歌框架", "一步步装", "直链下载，不用转存。按顺序装，装完回来复检打勾。")
    ConfigNotice(vm)
    when (brand) {
        Brand.VIVO -> Card { Text("vivo / iQOO 手机先看这里", fontWeight = FontWeight.Bold, color = Ink)
            Text("先到手机「设置 → 系统管理与升级」里找 Google 入口，有的话打开它，系统自带框架就齐了，只需要再装 Play 商店；没有这个入口，再按下面顺序装三件套。", fontSize = 13.sp, color = Sub) }
        Brand.HUAWEI -> Card { Text("华为 / 荣耀手机走 Gbox", fontWeight = FontWeight.Bold, color = Ink)
            Text("华为和荣耀不装三件套，装 Gbox 辅助，在 Gbox 里使用谷歌应用。", fontSize = 13.sp, color = Sub) }
        Brand.OTHER -> {}
    }
    if (androidRelease(sdk) == 0 && !huaweiLike)
        Card { Text("当前安卓版本暂未适配，服务框架包还没跟上，请稍后再试。", fontSize = 13.sp, color = Amber) }
    results.forEachIndexed { i, (c, st) ->
        val dl = vm.downloads[c.id] ?: DlState()
        Card {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically) {
                Text("第 ${i + 1} 步 · ${c.name}", fontWeight = FontWeight.Bold, color = Ink,
                    modifier = Modifier.weight(1f))
                Text(if (st.first == Status.OK) "✓ 已装好" else st.second,
                    color = statusColor(st.first), fontWeight = FontWeight.Bold, fontSize = 13.sp,
                    modifier = Modifier.weight(1f))
            }
            Text(c.desc, fontSize = 12.sp, color = Sub)
            if (st.first == Status.DISABLED)
                Text("已停用不用重新下载，请到手机「设置 → 应用」里找到它并开启，开启后点复检。",
                    fontSize = 12.sp, color = Sub)
            if (dl.installOpened && st.first != Status.OK)
                Text("如果刚才安装没成功（提示签名冲突或版本过低），请先卸载旧版再点下载安装；装好了点下面复检。",
                    fontSize = 12.sp, color = Amber)
            if (dl.msg.isNotEmpty()) Text(dl.msg, fontSize = 12.sp, color = Sub)
            if (dl.busy) {
                Spacer(Modifier.height(8.dp))
                LinearProgressIndicator(progress = { dl.fraction }, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(6.dp))
                MainBtn("取消下载") { vm.cancelDownload(c.id) }
            } else if (dl.readyApk != null) {
                Spacer(Modifier.height(8.dp))
                MainBtn("继续安装") { vm.installReady(c.id) }
            } else if (shouldShowDownload(st.first)) {
                Spacer(Modifier.height(8.dp))
                when (vm.configState) {
                    ConfigState.FAILED -> {
                        Text("清单读取失败，请点重试", fontSize = 13.sp, color = Red)
                        Spacer(Modifier.height(6.dp)); MainBtn("重试") { vm.loadConfig() }
                    }
                    ConfigState.LOADING ->
                        Text("清单正在读取", fontSize = 13.sp, color = Sub)
                    ConfigState.OK -> MainBtn("直链下载并安装") {
                        val entry = pickEntry(vm.entries, c.id, sdk)
                        if (entry == null || entry.chunks.isEmpty())
                            vm.downloads[c.id] = DlState(msg = "安装包清单还没更新好，请稍后再试，或到网站谷歌框架专区下载。")
                        else vm.startDownload(entry)
                    }
                }
            }
        }
    }
    ConnectTest()
    Spacer(Modifier.height(8.dp)); MainBtn("装完点这里复检", onClick = onRecheck)
}

@Composable fun ConnectTest() {
    val ctx = LocalContext.current
    var msg by remember { mutableStateOf("") }; var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    DisposableEffect(Unit) { // network change clears stale result
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { msg = "" }
            override fun onLost(network: Network) { msg = "" }
        }
        runCatching { cm?.registerDefaultNetworkCallback(cb) }
        onDispose { runCatching { cm?.unregisterNetworkCallback(cb) } }
    }
    Card {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("连通测试", fontWeight = FontWeight.Bold, color = Ink)
            Text(if (busy) "测速中…" else "点一下测速", color = Blue, fontWeight = FontWeight.Bold, fontSize = 13.sp,
                modifier = Modifier.clickable(role = Role.Button) { if (!busy) { busy = true
                    scope.launch { val r = withContext(Dispatchers.IO) { testGoogle() }
                        msg = r; busy = false } } })
        }
        Text(CONNECT_TEXT, fontSize = 12.sp, color = Sub)
        if (msg.isNotEmpty()) Text(msg, fontSize = 13.sp, fontWeight = FontWeight.Bold,
            color = if (msg.startsWith("测速通过")) Green else Red)
    }
}

private fun probe(url: String): Int {
    val c = URL(url).openConnection() as HttpURLConnection
    try {
        c.connectTimeout = 8000; c.readTimeout = 8000; c.instanceFollowRedirects = false
        c.setRequestProperty("User-Agent", UA)
        val code = c.responseCode
        if (!playProbeOk(code)) throw IllegalStateException("HTTP $code") // measured 204, see report
        return code
    } finally { c.disconnect() }
}

/** Both google.com and a Play domain must answer before claiming Play can open. Total budget ~16s. */
fun testGoogle(): String {
    val t0 = System.currentTimeMillis()
    return try {
        probe("https://www.google.com/generate_204")
        probe("https://play.googleapis.com/generate_204")
        "测速通过（${System.currentTimeMillis() - t0} 毫秒），可以打开谷歌。"
    } catch (e: UnknownHostException) { connectError("dns") }
    catch (e: SocketTimeoutException) { connectError("timeout") }
    catch (e: SSLException) { connectError("ssl") }
    catch (e: Exception) { connectError("other") }
}

@Composable fun FreeSub(nowMs: Long) {
    val ctx = LocalContext.current
    var msg by remember { mutableStateOf("") }
    val cal = Calendar.getInstance().apply { timeInMillis = nowMs }
    val remind = expiryReminder(cal.get(Calendar.DAY_OF_MONTH), cal.getActualMaximum(Calendar.DAY_OF_MONTH))
    Title("免费订阅", "免费订阅", "站内提供免费订阅，日常使用基本够用。领取方法、客户端下载和使用教程都在网站，按教程一步步操作即可。")
    if (remind != null) Card { Text(remind, color = Amber, fontWeight = FontWeight.Bold, fontSize = 13.sp) }
    Card { Text("① 前往网站领取", fontWeight = FontWeight.Bold, color = Ink)
        Text("点下面进入网站，点「网络加速」卡片，在页面底部领取免费订阅。领取不用注册登录。",
            fontSize = 13.sp, color = Sub) }
    Card { Text("② 按教程导入使用", fontWeight = FontWeight.Bold, color = Ink)
        Text("网站教程一步步写清，跟着做就行。每月 1 号到期，到期后回站内重新领取当月链接。", fontSize = 13.sp, color = Sub) }
    Card { Text("③ 遇到问题", fontWeight = FontWeight.Bold, color = Ink)
        Text("领取或使用中有什么问题，在网站网络加速页面进入互助专区发帖求助，写清手机型号和问题情况。", fontSize = 13.sp, color = Sub) }
    ConnectTest()
    if (msg.isNotEmpty()) Card { Text(msg, fontSize = 13.sp, color = Red) }
    Spacer(Modifier.height(8.dp))
    MainBtn("前往领取免费订阅") { msg = openUrl(ctx, "$SITE/vip") ?: "" }
}

@Composable fun Mine(vm: AppViewModel) {
    val ctx = LocalContext.current
    var msg by remember { mutableStateOf("") }
    Title("我的", "我的", "不登录也能用全部功能。")
    Card(onClick = { if (!vm.updateBusy) {
        if (vm.updateInfo != null) vm.startSelfUpdate() else vm.checkUpdate() } }) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("检查更新", fontWeight = FontWeight.Bold, color = Ink)
            vm.updateInfo?.let {
                Text("● 有新版本 ${it.version}", color = Red, fontWeight = FontWeight.Bold, fontSize = 13.sp) }
        }
        Text("当前版本 ${BuildConfig.VERSION_NAME}", fontSize = 12.sp, color = Sub)
        if (vm.updateMsg.isNotEmpty()) Text(vm.updateMsg, fontSize = 13.sp, color = Sub)
        if (vm.updateChecking) {
            Spacer(Modifier.height(8.dp))
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        } else if (vm.updateDownloading) {
            Spacer(Modifier.height(8.dp))
            if (vm.updateFraction > 0f)
                LinearProgressIndicator(progress = { vm.updateFraction }, modifier = Modifier.fillMaxWidth())
            else
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
    }
    if (vm.updateInfo != null && !vm.updateBusy && vm.updateReadyApk == null)
        MainBtn("立即更新到 ${vm.updateInfo!!.version}") { vm.startSelfUpdate() }
    if (vm.updateDownloading)
        MainBtn("取消下载") { vm.cancelSelfUpdate() }
    if (vm.updateReadyApk != null)
        MainBtn("继续安装") { vm.installUpdateReady() }
    Card(onClick = { msg = openUrl(ctx, "$SITE/help") ?: "" }) {
        Text("使用说明", fontWeight = FontWeight.Bold, color = Ink) }
    Card(onClick = { msg = "DustGo ${BuildConfig.VERSION_NAME} · 谷歌框架助手：检测三件套、一步步引导安装、连通测试。安装包走直链下载，不打包进应用。" }) {
        Text("关于 DustGo", fontWeight = FontWeight.Bold, color = Ink) }
    if (msg.isNotEmpty()) Card { Text(msg, fontSize = 13.sp, color = Sub) }
    MainBtn("官方网站") { msg = openUrl(ctx, SITE) ?: "" }
}
