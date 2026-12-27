package com.dustan.go

import android.content.Intent
import android.net.Uri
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import kotlinx.coroutines.*
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Calendar

private val Ink = Color(0xFF22303F); private val Sub = Color(0xFF4A5D72)
private val Glass = Color(0x8CFFFFFF); private val Green = Color(0xFF15803D)
private val Amber = Color(0xFFB45309); private val Red = Color(0xFFC22F2F); private val Blue = Color(0xFF2563EB)
const val CONFIG_URL = "https://cdn.jsdelivr.net/gh/15482105zl-wq/DustGo@main/config/packages.json"
const val SITE = "https://dustan.lovable.app"
const val CONNECT_TEXT = "测速通过，说明当前网络可以连上谷歌，Play 商店等谷歌应用就能正常打开使用；测速不通过，请先确认加速已经开启、节点已经选好，再重新测试。"

class MainActivity : ComponentActivity() {
    override fun onCreate(b: Bundle?) { super.onCreate(b); setContent { App() } }
}

@Composable fun App() {
    var tab by remember { mutableIntStateOf(0) }
    val ctx = LocalContext.current
    var refresh by remember { mutableIntStateOf(0) }
    val entries = remember { mutableStateListOf<PkgEntry>() }
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { runCatching { parseConfig(URL(CONFIG_URL).readText()) }.getOrNull() }?.let { entries.addAll(it) } }
    fun installed(pkg: String): String? = try { ctx.packageManager.getPackageInfo(pkg, 0).versionName } catch (e: Exception) { null }
    val sdk = Build.VERSION.SDK_INT
    val results = remember(refresh, entries.size) {
        COMPONENTS.take(3).map { c -> c to evaluate(c.id, installed(c.pkg), sdk, pickEntry(entries, c.id, sdk)?.version) }
    }
    Box(Modifier.fillMaxSize().background(Brush.linearGradient(listOf(Color(0xFFDFE8F2), Color(0xFFC3D2E4), Color(0xFFAEBFD6))))) {
        Column(Modifier.fillMaxSize().padding(16.dp)) {
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                when (tab) {
                    0 -> Home(results) { tab = 1 }
                    1 -> Guide(results, entries, sdk, installed = ::installed) { refresh++ }
                    2 -> FreeSub()
                    else -> Mine()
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
                            .clickable { tab = i }.padding(horizontal = 14.dp, vertical = 7.dp))
                }
            }
        }
    }
}

@Composable fun Title(tag: String, title: String, sub: String) {
    Text(tag, fontSize = 11.sp, color = Sub, letterSpacing = 2.sp)
    Text(title, fontSize = 27.sp, fontFamily = FontFamily.Serif, fontWeight = FontWeight.Bold, color = Ink)
    Text(sub, fontSize = 13.sp, color = Sub, modifier = Modifier.padding(vertical = 6.dp))
}
@Composable fun Card(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().padding(bottom = 10.dp).clip(RoundedCornerShape(18.dp)).background(Glass).padding(14.dp), content = content)
}
@Composable fun MainBtn(text: String, onClick: () -> Unit) {
    Button(onClick, Modifier.fillMaxWidth(), shape = RoundedCornerShape(999.dp),
        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFF4F8FC), contentColor = Ink)) { Text(text, fontWeight = FontWeight.Bold) }
}
fun statusColor(s: Status) = when (s) { Status.OK -> Green; Status.OUTDATED, Status.MISMATCH -> Amber; Status.MISSING -> Red }

@Composable fun Home(results: List<Pair<ComponentDef, Pair<Status, String>>>, go: () -> Unit) {
    Title("首页 · 只检测", "DustGo", "谷歌框架装没装对，一眼看清。本机安卓 ${androidRelease(Build.VERSION.SDK_INT)}。")
    results.forEach { (c, r) ->
        Card {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(c.name, fontWeight = FontWeight.Bold, color = Ink)
                Text(r.second, color = statusColor(r.first), fontWeight = FontWeight.Bold, fontSize = 13.sp)
            }
            Text(c.desc, fontSize = 12.sp, color = Sub)
        }
    }
    Card { Text("检测结果", fontWeight = FontWeight.Bold, color = Ink)
        Text(summary(results.map { it.second.first }), fontSize = 13.sp, color = Sub) }
    MainBtn("去补齐缺的", go)
}

@Composable fun Guide(results: List<Pair<ComponentDef, Pair<Status, String>>>, entries: List<PkgEntry>, sdk: Int,
                   installed: (String) -> String?, onRecheck: () -> Unit) {
    val ctx = LocalContext.current
    val brand = brandOf(Build.MANUFACTURER, Build.BRAND)
    Title("谷歌框架", "一步步装", "全部直链下载，国内直接下，不用转存。按顺序装，装完回来复检打勾。")
    when (brand) {
        Brand.VIVO -> Card { Text("vivo / iQOO 手机先看这里", fontWeight = FontWeight.Bold, color = Ink)
            Text("先到手机「设置 → 系统管理与升级」里找 Google 入口，有的话打开它，系统自带框架就齐了，只需要再装 Play 商店；没有这个入口，再按下面顺序装三件套。", fontSize = 13.sp, color = Sub) }
        Brand.HUAWEI -> Card { Text("华为手机走 Gbox", fontWeight = FontWeight.Bold, color = Ink)
            Text("华为不装三件套，装 Gbox 辅助，在 Gbox 里使用谷歌应用。", fontSize = 13.sp, color = Sub) }
        Brand.OTHER -> {}
    }
    val steps = if (brand == Brand.HUAWEI) listOf(COMPONENTS[3]) else COMPONENTS.take(3)
    steps.forEachIndexed { i, c ->
        val st = if (c.id == "gbox") evaluate(c.id, installed(c.pkg), sdk, null)
                 else results.firstOrNull { it.first.id == c.id }?.second ?: (Status.MISSING to "没装")
        var msg by remember(c.id) { mutableStateOf("") }
        var busy by remember(c.id) { mutableStateOf(false) }
        Card {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("第 ${i + 1} 步 · ${c.name}", fontWeight = FontWeight.Bold, color = Ink)
                Text(if (st.first == Status.OK) "✓ 已装好" else st.second, color = statusColor(st.first), fontWeight = FontWeight.Bold, fontSize = 13.sp)
            }
            Text(c.desc, fontSize = 12.sp, color = Sub)
            if (msg.isNotEmpty()) Text(msg, fontSize = 12.sp, color = Sub)
            if (st.first != Status.OK) {
                Spacer(Modifier.height(8.dp))
                MainBtn(if (busy) "下载中，请稍候…" else "直链下载并安装") {
                    if (!busy) { busy = true
                        CoroutineScope(Dispatchers.IO).launch {
                            val entry = pickEntry(entries, c.id, sdk)
                            val r = if (entry == null || entry.chunks.isEmpty()) "安装包清单还没更新好，请稍后再试，或到网站谷歌框架专区下载。"
                            else downloadAndInstall(ctx, entry) { p -> withContext(Dispatchers.Main) { msg = p } }
                            withContext(Dispatchers.Main) { msg = r; busy = false }
                        } }
                }
            }
        }
    }
    ConnectTest()
    Spacer(Modifier.height(8.dp)); MainBtn("装完点这里复检", onRecheck)
}

@Composable fun ConnectTest() {
    var msg by remember { mutableStateOf("") }; var busy by remember { mutableStateOf(false) }
    Card {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("连通测试", fontWeight = FontWeight.Bold, color = Ink)
            Text(if (busy) "测速中…" else "点一下测速", color = Blue, fontWeight = FontWeight.Bold, fontSize = 13.sp,
                modifier = Modifier.clickable { if (!busy) { busy = true
                    CoroutineScope(Dispatchers.IO).launch { val r = testGoogle(); withContext(Dispatchers.Main) { msg = r; busy = false } } } })
        }
        Text(CONNECT_TEXT, fontSize = 12.sp, color = Sub)
        if (msg.isNotEmpty()) Text(msg, fontSize = 13.sp, fontWeight = FontWeight.Bold,
            color = if (msg.startsWith("测速通过")) Green else Red)
    }
}

fun testGoogle(): String = try {
    val t0 = System.currentTimeMillis()
    val c = URL("https://www.google.com/generate_204").openConnection() as HttpURLConnection
    c.connectTimeout = 8000; c.readTimeout = 8000; c.instanceFollowRedirects = false
    val code = c.responseCode; c.disconnect()
    if (code == 204) "测速通过（${System.currentTimeMillis() - t0} 毫秒），可以打开谷歌。" else "测速不通过（返回 $code），请确认加速已开启、节点已选好后重试。"
} catch (e: Exception) { "测速不通过，请确认加速已开启、节点已选好后重试。" }

/** Chunked download with per-chunk resume/retry, assemble, SHA-256 verify, then system installer. */
suspend fun downloadAndInstall(ctx: android.content.Context, e: PkgEntry, progress: suspend (String) -> Unit): String {
    val dir = File(ctx.cacheDir, "pkgs/${e.id}").apply { mkdirs() }
    val parts = e.chunks.mapIndexed { i, url -> File(dir, "part$i") to url }
    for ((i, pu) in parts.withIndex()) {
        val (f, url) = pu
        if (f.exists() && f.length() > 0) { progress("第 ${i + 1}/${parts.size} 块已下载，继续…"); continue }
        var ok = false
        for (attempt in 1..3) {
            try {
                progress("正在下载第 ${i + 1}/${parts.size} 块…")
                val tmp = File(dir, "part$i.tmp")
                URL(url).openConnection().apply { setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/120.0 Mobile Safari/537.36") }.getInputStream().use { input -> tmp.outputStream().use { input.copyTo(it) } }
                if (tmp.length() == 0L) throw IllegalStateException("empty")
                tmp.renameTo(f); ok = true; break
            } catch (ex: Exception) { if (attempt == 3) return "下载失败，请检查网络后重试（已下载的块会保留，不用从头来）。" }
        }
        if (!ok) return "下载失败，请重试。"
    }
    val apk = File(dir, "${e.id}.apk")
    apk.outputStream().use { out -> parts.forEach { (f, _) -> f.inputStream().use { it.copyTo(out) } } }
    if (e.size > 0 && apk.length() != e.size) return "安装包大小对不上，已停止安装，请重新下载。"
    if (e.sha256.isNotEmpty()) {
        val digest = MessageDigest.getInstance("SHA-256")
        apk.inputStream().use { val buf = ByteArray(1 shl 16); while (true) { val n = it.read(buf); if (n < 0) break; digest.update(buf, 0, n) } }
        val hex = digest.digest().joinToString("") { "%02x".format(it) }
        if (!hex.equals(e.sha256, true)) { apk.delete(); return "安装包校验没通过，已删除，请重新下载。" }
    }
    progress("校验通过，正在打开安装…")
    val uri = FileProvider.getUriForFile(ctx, "com.dustan.go.files", apk)
    withContext(Dispatchers.Main) {
        ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
    }
    return "已打开系统安装，装完回来点复检。"
}

@Composable fun FreeSub() {
    val ctx = LocalContext.current
    val cal = Calendar.getInstance()
    val remind = expiryReminder(cal.get(Calendar.DAY_OF_MONTH), cal.getActualMaximum(Calendar.DAY_OF_MONTH))
    Title("免费订阅", "免费订阅", "站内提供免费订阅，日常使用基本够用。领取方法、客户端下载和使用教程都在网站，按教程一步步操作即可。")
    if (remind != null) Card { Text(remind, color = Amber, fontWeight = FontWeight.Bold, fontSize = 13.sp) }
    Card { Text("① 前往网站领取", fontWeight = FontWeight.Bold, color = Ink)
        Text("进入站内网络加速页面领取，不用注册登录。", fontSize = 13.sp, color = Sub) }
    Card { Text("② 按教程导入使用", fontWeight = FontWeight.Bold, color = Ink)
        Text("网站教程一步步写清，跟着做就行。每月 1 号到期，到期后回站内重新领取当月链接。", fontSize = 13.sp, color = Sub) }
    ConnectTest()
    Spacer(Modifier.height(8.dp))
    MainBtn("前往领取免费订阅") { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("$SITE/accelerate"))) }
}

@Composable fun Mine() {
    val ctx = LocalContext.current
    var msg by remember { mutableStateOf("") }
    Title("我的", "我的", "不登录也能用全部功能，登录只留互助专区发帖回帖。")
    listOf("检查更新" to "", "互助专区" to "$SITE/forum", "使用说明" to "$SITE/help", "关于 DustGo" to "").forEach { (t, url) ->
        Card { Text(t, fontWeight = FontWeight.Bold, color = Ink, modifier = Modifier.fillMaxWidth().clickable {
            when {
                url.isNotEmpty() -> ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                t == "关于 DustGo" -> msg = "DustGo 1.0.0 · 谷歌框架助手：检测三件套、一步步引导安装、连通测试。安装包走直链下载，不打包进应用。"
                else -> CoroutineScope(Dispatchers.IO).launch {
                    val r = try {
                        val j = URL("https://api.github.com/repos/15482105zl-wq/DustGo/releases/latest").readText()
                        val tag = Regex("\"tag_name\"\\s*:\\s*\"v?([^\"]+)\"").find(j)?.groupValues?.get(1) ?: ""
                        if (compareVersion(tag, "1.0.0") > 0) "有新版本 $tag，请到网站或仓库下载更新。" else "已是最新版本 1.0.0。"
                    } catch (e: Exception) { "检查更新失败，请检查网络后重试。" }
                    withContext(Dispatchers.Main) { msg = r }
                }
            } }) }
    }
    if (msg.isNotEmpty()) Card { Text(msg, fontSize = 13.sp, color = Sub) }
    MainBtn("打开网站 dustan.lovable.app") { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(SITE))) }
}
