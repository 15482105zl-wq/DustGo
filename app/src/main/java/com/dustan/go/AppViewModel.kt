package com.dustan.go

import android.app.Application
import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** True while the activity is in foreground; set from MainActivity onResume/onPause. */
object Foreground { @Volatile var isForeground = false }

data class DlState(val busy: Boolean = false, val fraction: Float = 0f, val msg: String = "",
                   val readyApk: String? = null)

enum class ConfigState { LOADING, OK, FAILED }

/**
 * Holds download + config + update state across tab switches and rotation.
 * Long downloads run in viewModelScope (application process); valid chunks persist on disk,
 * so process death resumes from held chunks. No foreground service / WorkManager (see report).
 */
class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val ctx: Context get() = getApplication()
    private val prefs = app.getSharedPreferences("dustgo", Context.MODE_PRIVATE)

    var entries by mutableStateOf<List<PkgEntry>>(emptyList()); private set
    var configState by mutableStateOf(ConfigState.LOADING); private set
    val downloads = mutableStateMapOf<String, DlState>()
    private val jobs = mutableMapOf<String, Job>()

    // ---- update ----
    var updateInfo by mutableStateOf<ReleaseInfo?>(null); private set
    var showUpdateDialog by mutableStateOf(false); private set
    var updateMsg by mutableStateOf(""); private set
    var updateBusy by mutableStateOf(false); private set
    var updateFraction by mutableStateOf(0f); private set
    var updateReadyApk by mutableStateOf<String?>(null); private set
    private var updateJob: Job? = null
    private var autoCheckedThisLaunch = false

    init {
        // Show last known newer version on the Mine row immediately, before today's check runs.
        prefs.getString("known_latest", "")?.takeIf { it.isNotBlank() }?.let { v ->
            if (compareVersion(v, BuildConfig.VERSION_NAME) > 0)
                updateInfo = ReleaseInfo(v, "", emptyList(), 0)
        }
        loadConfig(); autoCheckUpdate()
    }

    fun loadConfig() {
        if (configState == ConfigState.LOADING && entries.isNotEmpty()) return
        configState = ConfigState.LOADING
        viewModelScope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { parseConfig(fetchText(CONFIG_URLS)) } }
            r.onSuccess { entries = it; configState = ConfigState.OK }
             .onFailure { configState = ConfigState.FAILED }
        }
    }

    fun startDownload(entry: PkgEntry) {
        if (jobs[entry.id]?.isActive == true) return // one task per package
        downloads[entry.id] = DlState(busy = true, msg = "准备下载…")
        jobs[entry.id] = viewModelScope.launch {
            val result = downloadPackage(ctx.cacheDir, entry) { f, m ->
                withContext(Dispatchers.Main) {
                    downloads[entry.id] = DlState(busy = true, fraction = f, msg = m)
                }
            }
            when (result) {
                is DlResult.Failed -> downloads[entry.id] = DlState(msg = result.message)
                is DlResult.Ready -> {
                    val info = withContext(Dispatchers.IO) { archiveInfo(ctx, result.apk) }
                    if (info == null || !verifyPackage(entry.id, info.first, info.second)) {
                        result.apk.parentFile?.deleteRecursively()
                        downloads[entry.id] = DlState(msg = "安装包包名或签名对不上，已拒绝安装并清掉文件，请重新下载。")
                    } else if (Foreground.isForeground) {
                        val err = openInstaller(ctx, result.apk)
                        downloads[entry.id] = DlState(msg = err ?: "已打开系统安装，装完回来点复检。",
                            readyApk = if (err != null) result.apk.absolutePath else null)
                    } else {
                        downloads[entry.id] = DlState(msg = "下载完成，点「继续安装」。",
                            readyApk = result.apk.absolutePath)
                    }
                }
            }
        }.also { job -> job.invokeOnCompletion { if (it is CancellationException)
            downloads[entry.id] = DlState(msg = "已取消下载，已下载的块会保留。") } }
    }

    fun cancelDownload(id: String) { jobs[id]?.cancel() }

    fun installReady(id: String) {
        val path = downloads[id]?.readyApk ?: return
        val err = openInstaller(ctx, File(path))
        downloads[id] = DlState(msg = err ?: "已打开系统安装，装完回来点复检。",
            readyApk = if (err != null) path else null)
    }

    fun busyIds(): Set<String> = jobs.filterValues { it.isActive }.keys

    // ---- self update ----
    private fun autoCheckUpdate() {
        if (autoCheckedThisLaunch) return; autoCheckedThisLaunch = true
        val now = System.currentTimeMillis()
        if (!shouldAutoCheck(prefs.getLong("last_update_check", 0), 0, now)) return
        checkUpdate(auto = true)
    }

    fun checkUpdate(auto: Boolean = false) {
        if (updateBusy) return
        updateBusy = true; if (!auto) updateMsg = "正在检查更新…"
        viewModelScope.launch {
            val r = withContext(Dispatchers.IO) { runCatching {
                parseRelease(fetchText(listOf(
                    "https://api.github.com/repos/15482105zl-wq/DustGo/releases/latest")))
            } }
            updateBusy = false
            val info = r.getOrNull()
            if (info == null) { if (!auto) updateMsg = "检查更新失败，请检查网络后重试。"; return@launch }
            prefs.edit().putLong("last_update_check", System.currentTimeMillis()).apply()
            if (compareVersion(info.version, BuildConfig.VERSION_NAME) > 0) {
                updateInfo = info
                prefs.edit().putString("known_latest", info.version).apply()
                val dismissed = prefs.getString("dismissed_update", "") == info.version
                if (!auto) updateMsg = "有新版本 ${info.version}（当前 ${BuildConfig.VERSION_NAME}），点「立即更新」在应用内下载安装。"
                if (!auto || !dismissed) showUpdateDialog = true
            } else {
                updateInfo = null
                prefs.edit().remove("known_latest").apply()
                if (!auto) updateMsg = "已是最新版本 ${BuildConfig.VERSION_NAME}。"
            }
        }
    }

    fun dismissUpdateDialog(neverThisVersion: Boolean) {
        showUpdateDialog = false
        if (neverThisVersion) updateInfo?.let {
            prefs.edit().putString("dismissed_update", it.version).apply() }
    }

    fun startSelfUpdate() {
        val info = updateInfo ?: return
        if (updateJob?.isActive == true) return
        showUpdateDialog = false; updateBusy = true; updateFraction = 0f
        updateMsg = "正在下载新版 ${info.version}…"
        updateJob = viewModelScope.launch {
            val dst = File(File(ctx.cacheDir, "updates"), "DustGo-${info.version}.apk")
            when (val result = downloadSingle(dst, info.apkUrls, info.apkSize) { f, m ->
                withContext(Dispatchers.Main) { updateFraction = f; updateMsg = m } }) {
                is DlResult.Failed -> { updateBusy = false; updateMsg = result.message }
                is DlResult.Ready -> {
                    val arch = withContext(Dispatchers.IO) { archiveInfo(ctx, result.apk) }
                    val own = withContext(Dispatchers.IO) { ownCerts(ctx) }
                    updateBusy = false
                    if (arch == null || !verifySelfUpdate(arch.first, arch.second, own)) {
                        result.apk.delete()
                        updateMsg = "新版安装包包名或签名对不上，已拒绝安装，请稍后重试。"
                    } else if (Foreground.isForeground) {
                        val err = openInstaller(ctx, result.apk)
                        updateMsg = err ?: "已打开系统安装，装完即是新版。"
                        updateReadyApk = if (err != null) result.apk.absolutePath else null
                    } else {
                        updateMsg = "新版下载完成，点「继续安装」。"
                        updateReadyApk = result.apk.absolutePath
                    }
                }
            }
        }.also { job -> job.invokeOnCompletion { if (it is CancellationException) {
            updateBusy = false; updateMsg = "已取消下载新版。" } } }
    }

    fun cancelSelfUpdate() { updateJob?.cancel() }

    fun installUpdateReady() {
        val path = updateReadyApk ?: return
        val err = openInstaller(ctx, File(path))
        updateMsg = err ?: "已打开系统安装，装完即是新版。"
        if (err == null) updateReadyApk = null
    }
}
