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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import javax.net.ssl.SSLException

private val Ink = Color(0xFF22303F); private val Sub = Color(0xFF4A5D72)
private val Glass = Color(0x8CFFFFFF); private val Green = Color(0xFF15803D)
private val Amber = Color(0xFFB45309); private val Red = Color(0xFFC22F2F); private val Blue = Color(0xFF2563EB)
const val SITE = "https://dustan.lovable.app"
const val CONNECT_TEXT = "测一下能不能连上谷歌。连不上，去领取免费订阅，开启后再测。"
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

fun installedInfo(ctx: Context, pkg: String): InstalledInfo? = try {
    val info = ctx.packageManager.getPackageInfo(pkg, 0)
    InstalledInfo(info.versionName, info.applicationInfo?.enabled ?: true)
} catch (e: PackageManager.NameNotFoundException) { null }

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
    val sdk = Build.VERSION.SDK_INT
    val shown = COMPONENTS.take(3)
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
                    0 -> Home(results, vm, sdk)
                    else -> About(vm)
                }
            }
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(999.dp)).background(Glass).padding(6.dp),
                horizontalArrangement = Arrangement.SpaceAround) {
                listOf("首页", "关于").forEachIndexed { i, t ->
                    val label = if (i == 1 && vm.updateInfo != null) "$t ●" else t
                    Text(label, fontSize = 13.sp, fontWeight = if (tab == i) FontWeight.Bold else FontWeight.Normal,
                        color = if (i == 1 && vm.updateInfo != null && tab != i) Red else if (tab == i) Ink else Sub,
                        modifier = Modifier.clip(RoundedCornerShape(999.dp))
                            .background(if (tab == i) Color.White else Color.Transparent)
                            .semantics { selected = tab == i }
                            .clickable(role = Role.Tab) { tab = i }.padding(horizontal = 22.dp, vertical = 7.dp))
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
            confirmButton = { TextButton(onClick = { tab = 1; vm.startSelfUpdate() }) { Text("立即更新") } },
            dismissButton = {
                Row {
                    TextButton(onClick = { vm.dismissUpdateDialog(false) }) { Text("稍后提示") }
                    TextButton(onClick = { vm.dismissUpdateDialog(true) }) { Text("不再提示") }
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
@Composable fun MainBtn(text: String, enabled: Boolean = true, onClick: () -> Unit) {
    Button(onClick, Modifier.fillMaxWidth(), enabled = enabled, shape = RoundedCornerShape(999.dp),
        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFF4F8FC), contentColor = Ink)) {
        Text(text, fontWeight = FontWeight.Bold) }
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
    Text(text, fontSize = 13.sp, color = Blue, textDecoration = TextDecoration.Underline,
        modifier = Modifier.clickable(role = Role.Button, onClick = onClick).padding(vertical = 2.dp))
}
@Composable fun ListRow(title: String, subtitle: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(bottom = 10.dp).clip(RoundedCornerShape(18.dp))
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

fun sizeText(bytes: Long): String =
    if (bytes >= 1024L * 1024) "${bytes / (1024 * 1024)} MB" else "${bytes / 1024} KB"

@Composable fun Home(results: List<Pair<ComponentDef, Pair<Status, String>>>, vm: AppViewModel, sdk: Int) {
    val ctx = LocalContext.current
    var msg by remember { mutableStateOf("") }
    var showHuawei by remember { mutableStateOf(false) }
    Title("谷歌框架", "三件套直链下载，点下载即可安装")
    if (androidRelease(sdk) == 0)
        Card { Text("当前安卓版本暂未适配，服务框架包还没跟上，请稍后再试。", fontSize = 13.sp, color = Amber) }
    results.forEach { (c, st) ->
        val dl = vm.downloads[c.id] ?: DlState()
        val entry = pickEntry(vm.entries, c.id, sdk)
        Card {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically) {
                Text(c.name, fontWeight = FontWeight.Bold, color = Ink, modifier = Modifier.weight(1f))
                when {
                    dl.busy -> PillBtn("取消下载") { vm.cancelDownload(c.id) }
                    dl.readyApk != null -> PillBtn("继续安装") { vm.installReady(c.id) }
                    shouldShowDownload(st.first) -> PillBtn(
                        if (st.first == Status.MISSING) "下载" else "更新",
                        enabled = vm.configState != ConfigState.LOADING) {
                        when (vm.configState) {
                            ConfigState.FAILED -> vm.loadConfig()
                            ConfigState.LOADING -> {}
                            ConfigState.OK ->
                                if (entry == null || entry.chunks.isEmpty())
                                    vm.downloads[c.id] = DlState(msg = "安装包清单还没更新好，请稍后再试。")
                                else vm.startDownload(entry)
                        }
                    }
                    else -> Text(if (st.first == Status.OK) "✓ 已装好" else st.second,
                        color = statusColor(st.first), fontWeight = FontWeight.Bold, fontSize = 13.sp)
                }
            }
            Text(c.desc, fontSize = 12.sp, color = Sub)
            if (st.first != Status.OK)
                Text(st.second + if (entry != null) " · 可直接下载 · ${sizeText(entry.size)}" else " · 可直接下载",
                    fontSize = 12.sp, color = statusColor(st.first))
            if (st.first == Status.DISABLED)
                Text("已停用不用重新下载，请到手机「设置 → 应用」里找到它并开启。",
                    fontSize = 12.sp, color = Sub)
            if (dl.installOpened && st.first != Status.OK)
                Text("如果刚才安装没成功（提示签名冲突或版本过低），请先卸载旧版再点下载安装。",
                    fontSize = 12.sp, color = Amber)
            if (dl.msg.isNotEmpty()) Text(dl.msg, fontSize = 12.sp, color = Sub)
            if (dl.busy) {
                Spacer(Modifier.height(8.dp))
                LinearProgressIndicator(progress = { dl.fraction }, modifier = Modifier.fillMaxWidth())
            }
            if (vm.configState == ConfigState.FAILED)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("清单读取失败", fontSize = 13.sp, color = Red)
                    Spacer(Modifier.width(10.dp))
                    PillBtn("重试") { vm.loadConfig() }
                }
            if (vm.configState == ConfigState.LOADING)
                Text("清单正在读取", fontSize = 13.sp, color = Sub)
        }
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
    Text(buildAnnotatedString {
        append("三件套如不能正常点击下载更新，请到")
        withStyle(SpanStyle(color = Blue, textDecoration = TextDecoration.Underline)) { append("网盘下载") }
        append("并按顺序安装。")
    }, fontSize = 12.sp, color = Sub,
        modifier = Modifier.clickable(role = Role.Button) {
            msg = openUrl(ctx, "https://wwwa.qyshare.com/s/c1rwbr") ?: "" }.padding(vertical = 3.dp))
    Text("华为鸿蒙系统方案", fontSize = 12.sp, color = Blue,
        modifier = Modifier.clickable(role = Role.Button) { showHuawei = true }.padding(vertical = 3.dp))
    if (showHuawei) {
        AlertDialog(
            onDismissRequest = { showHuawei = false },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(HUAWEI_TEXT, fontSize = 13.sp, color = Ink)
                    Spacer(Modifier.height(10.dp))
                    HUAWEI_COMPONENTS.forEach { c -> HuaweiDownload(c, vm, sdk) }
                }
            },
            confirmButton = { TextButton(onClick = { showHuawei = false }) { Text("知道了") } })
    }
}

/** One direct-download row inside the Huawei dialog; reuses the same download state as home cards. */
@Composable fun HuaweiDownload(c: ComponentDef, vm: AppViewModel, sdk: Int) {
    val ctx = LocalContext.current
    val entry = pickEntry(vm.entries, c.id, sdk)
    val st = evaluate(c.id, installedInfo(ctx, c.pkg), sdk, entry?.version)
    val dl = vm.downloads[c.id] ?: DlState()
    val label = if (c.id == "gbox") "GBox" else "GSpace"
    Column(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically) {
            Text(label + if (entry != null) " · ${entry.version} · ${sizeText(entry.size)}" else "",
                fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Ink,
                modifier = Modifier.weight(1f))
            when {
                dl.busy -> PillBtn("取消下载") { vm.cancelDownload(c.id) }
                dl.readyApk != null -> PillBtn("继续安装") { vm.installReady(c.id) }
                shouldShowDownload(st.first) -> PillBtn(
                    if (st.first == Status.MISSING) "下载 $label" else "更新 $label",
                    enabled = vm.configState != ConfigState.LOADING) {
                    when (vm.configState) {
                        ConfigState.FAILED -> vm.loadConfig()
                        ConfigState.LOADING -> {}
                        ConfigState.OK ->
                            if (entry == null || entry.chunks.isEmpty())
                                vm.downloads[c.id] = DlState(msg = "安装包清单还没更新好，请稍后再试。")
                            else vm.startDownload(entry)
                    }
                }
                else -> Text(if (st.first == Status.OK) "✓ 已装好" else st.second,
                    color = statusColor(st.first), fontWeight = FontWeight.Bold, fontSize = 13.sp)
            }
        }
        if (shouldShowDownload(st.first))
            Text(st.second, fontSize = 12.sp, color = statusColor(st.first))
        if (st.first == Status.DISABLED)
            Text("已停用不用重新下载，请到手机「设置 → 应用」里找到它并开启。",
                fontSize = 12.sp, color = Sub)
        if (dl.installOpened && st.first != Status.OK)
            Text("如果刚才安装没成功（提示签名冲突或版本过低），请先卸载旧版再点下载安装。",
                fontSize = 12.sp, color = Amber)
        if (dl.msg.isNotEmpty()) Text(dl.msg, fontSize = 12.sp, color = Sub)
        if (dl.busy) {
            Spacer(Modifier.height(6.dp))
            LinearProgressIndicator(progress = { dl.fraction }, modifier = Modifier.fillMaxWidth())
        }
        if (vm.configState == ConfigState.FAILED)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("清单读取失败", fontSize = 13.sp, color = Red)
                Spacer(Modifier.width(10.dp))
                PillBtn("重试") { vm.loadConfig() }
            }
        if (vm.configState == ConfigState.LOADING)
            Text("清单正在读取", fontSize = 13.sp, color = Sub)
    }
}

@Composable fun ConnectTest() {
    val ctx = LocalContext.current
    var msg by remember { mutableStateOf("") }; var busy by remember { mutableStateOf(false) }
    var linkMsg by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    DisposableEffect(Unit) { // network change clears stale result
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
        val cb = object : ConnectivityManager.NetworkCallback() {
            // Callbacks arrive on ConnectivityThread; Compose state writes go to main.
            override fun onAvailable(network: Network) { mainHandler.post { msg = "" } }
            override fun onLost(network: Network) { mainHandler.post { msg = "" } }
        }
        runCatching { cm?.registerDefaultNetworkCallback(cb) }
        onDispose { runCatching { cm?.unregisterNetworkCallback(cb) } }
    }
    Card {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically) {
            Text("连通测试", fontWeight = FontWeight.Bold, color = Ink)
            PillBtn(if (busy) "测试中…" else "开始测试") {
                if (!busy) { busy = true
                    scope.launch { val r = withContext(Dispatchers.IO) { testGoogle() }
                        msg = r; busy = false } }
            }
        }
        Text(CONNECT_TEXT, fontSize = 12.sp, color = Sub)
        if (msg.isNotEmpty()) Text(msg, fontSize = 13.sp, fontWeight = FontWeight.Bold,
            color = if (msg.startsWith("测速通过")) Green else Red)
        LinkText("领取免费订阅") { linkMsg = openUrl(ctx, "$SITE/accelerate") ?: "" }
        if (linkMsg.isNotEmpty()) Text(linkMsg, fontSize = 12.sp, color = Red)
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

@Composable fun About(vm: AppViewModel) {
    val ctx = LocalContext.current
    var msg by remember { mutableStateOf("") }
    var showApps by remember { mutableStateOf(false) }
    var appMsg by remember { mutableStateOf("") }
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
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("版本 ${BuildConfig.VERSION_NAME}", fontSize = 13.sp, color = Sub)
            Spacer(Modifier.width(14.dp))
            Text("检查更新", fontSize = 13.sp, color = Blue, fontWeight = FontWeight.Bold,
                modifier = Modifier.clickable(role = Role.Button) {
                    if (!vm.updateBusy) {
                        if (vm.updateInfo != null) vm.startSelfUpdate() else vm.checkUpdate() }
                }.padding(vertical = 4.dp))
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
        if (vm.updateDownloading) {
            Spacer(Modifier.height(12.dp))
            PillBtn("取消下载") { vm.cancelSelfUpdate() }
        }
        if (vm.updateReadyApk != null) {
            Spacer(Modifier.height(12.dp))
            PillBtn("继续安装") { vm.installUpdateReady() }
        }
        Spacer(Modifier.height(18.dp))
        Card {
            Text("开源项目", fontWeight = FontWeight.Bold, color = Ink)
            Text("DustGo 是开源软件，源代码公开在 GitHub，任何人都可以查看、学习和改进。",
                fontSize = 12.sp, color = Sub)
            Row(Modifier.padding(top = 8.dp)) {
                PillBtn("GitHub 源代码") { msg = openUrl(ctx, "https://github.com/15482105zl-wq/DustGo") ?: "" }
                Spacer(Modifier.width(10.dp))
                PillBtn("开源许可证") { msg = openUrl(ctx, "https://github.com/15482105zl-wq/DustGo/blob/main/LICENSE") ?: "" }
            }
            Text("许可证：Apache License 2.0", fontSize = 12.sp, color = Sub)
        }
        ListRow("我们的开源应用", "DustOra · DustSkip 免费开源") { appMsg = ""; showApps = true }
        ListRow("官方网站", "dustan.lovable.app") { msg = openUrl(ctx, SITE) ?: "" }
        if (msg.isNotEmpty()) Text(msg, fontSize = 13.sp, color = Red, textAlign = TextAlign.Center)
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
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(app.name, fontWeight = FontWeight.Bold, color = Ink)
                                Spacer(Modifier.width(8.dp))
                                Text("开源项目", fontSize = 11.sp, color = Blue)
                            }
                            Spacer(Modifier.height(4.dp))
                            Text(app.desc, fontSize = 13.sp, color = Sub)
                            val dl = vm.downloads[vm.openAppKey(app)] ?: DlState()
                            if (dl.busy) {
                                Spacer(Modifier.height(10.dp))
                                if (dl.fraction > 0f)
                                    LinearProgressIndicator(progress = { dl.fraction },
                                        modifier = Modifier.fillMaxWidth())
                                else LinearProgressIndicator(Modifier.fillMaxWidth())
                            }
                            Row(Modifier.padding(top = 10.dp)) {
                                when {
                                    dl.busy -> PillBtn("取消下载") { vm.cancelOpenAppDownload(app) }
                                    dl.readyApk != null -> {
                                        PillBtn("继续安装") { vm.installReady(vm.openAppKey(app)) }
                                        Spacer(Modifier.width(10.dp))
                                        PillBtn("重新下载") { vm.redownloadOpenApp(app) }
                                    }
                                    else -> PillBtn("下载") { appMsg = ""; vm.startOpenAppDownload(app) }
                                }
                                Spacer(Modifier.width(10.dp))
                                PillBtn("GitHub 源码") { appMsg = openUrl(ctx, app.sourceUrl) ?: "" }
                            }
                            if (dl.msg.isNotEmpty()) {
                                Spacer(Modifier.height(6.dp))
                                Text(dl.msg, fontSize = 12.sp,
                                    color = if (dl.busy || dl.installOpened || dl.cancelled || dl.readyApk != null) Sub else Red)
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showApps = false; appMsg = "" }) { Text("关闭") } })
    }
}
