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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.HttpURLConnection

/** True while the activity is in foreground; set from MainActivity onResume/onPause. */
object Foreground { @Volatile var isForeground = false }

data class DlState(val busy: Boolean = false, val fraction: Float = 0f, val msg: String = "",
                   val readyApk: String? = null, val installOpened: Boolean = false,
                   val cancelled: Boolean = false, val readySha256: String = "")

enum class ConfigState { LOADING, OK, FAILED }

/**
 * Holds download + config + update state across tab switches and rotation.
 * Long downloads run in viewModelScope (application process); valid chunks persist on disk,
 * so process death resumes from held chunks. No foreground service / WorkManager (see report).
 * Restarting a download cancelAndJoins the old job first and a GenerationGuard stops the
 * old task from overwriting the new task's state.
 */
class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val ctx: Context get() = getApplication()
    private val prefs = app.getSharedPreferences("dustgo", Context.MODE_PRIVATE)

    var entries by mutableStateOf<List<PkgEntry>>(emptyList()); private set
    var configState by mutableStateOf(ConfigState.LOADING); private set
    private var configJob: Job? = null
    val downloads = mutableStateMapOf<String, DlState>()
    private val jobs = mutableMapOf<String, Job>()
    private val dlGuards = mutableMapOf<String, GenerationGuard>()
    private val dlGates = mutableMapOf<String, SerialGate>() // one writer per package, cancel+restart safe
    private val dlTrackers = mutableMapOf<String, ConnTracker<HttpURLConnection>>()
    private fun newTracker(key: String): ConnTracker<HttpURLConnection> =
        ConnTracker<HttpURLConnection> { it.disconnect() }.also { dlTrackers[key] = it }
    private fun disconnectTracker(key: String) {
        val t = dlTrackers.remove(key) ?: return
        viewModelScope.launch(Dispatchers.IO) { t.closeAndDisconnectAll() }
    }

    // ---- update ----
    var updateInfo by mutableStateOf<ReleaseInfo?>(null); private set
    var showUpdateDialog by mutableStateOf(false); private set
    var updateMsg by mutableStateOf(""); private set
    var updateChecking by mutableStateOf(false); private set
    var updateDownloading by mutableStateOf(false); private set
    val updateBusy: Boolean get() = updateChecking || updateDownloading
    var updateFraction by mutableStateOf(0f); private set
    var updateReadyApk by mutableStateOf<String?>(null); private set
    private var updateReadySha256 = ""
    private var updateJob: Job? = null
    private var checkJob: Job? = null
    private val updateGuard = GenerationGuard()
    private val updateGate = SerialGate() // self-update has its own lock
    private var autoCheckedThisLaunch = false
    private var snoozedThisLaunch = false // 稍后提示: no auto re-pop this launch, next launch pops again

    init {
        // Known newer version: show on the Mine row and pop the dialog on launch
        // (unless dismissed for this version), even inside the 24h auto-check throttle.
        val known = prefs.getString("known_latest", "")
        if (shouldShowKnownUpdateDialog(known, BuildConfig.VERSION_NAME,
                prefs.getString("dismissed_update", ""))) {
            updateInfo = ReleaseInfo(known!!, "", emptyList(), 0)
            showUpdateDialog = true
        } else if (!known.isNullOrBlank() &&
            compareVersion(known, BuildConfig.VERSION_NAME) > 0) {
            updateInfo = ReleaseInfo(known, "", emptyList(), 0)
        }
        loadConfig(); autoCheckUpdate()
    }

    fun loadConfig() {
        if (configJob?.isActive == true) return
        configState = ConfigState.LOADING
        configJob = viewModelScope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { fetchConfig(CONFIG_URLS) } }
            r.onSuccess { entries = it; configState = ConfigState.OK }
             .onFailure { configState = ConfigState.FAILED }
        }
    }

    fun startDownload(entry: PkgEntry) {
        val guard = dlGuards.getOrPut(entry.id) { GenerationGuard() }
        val gen = guard.next()
        val old = jobs[entry.id]
        downloads[entry.id] = DlState(busy = true, msg = "准备下载…")
        val gate = dlGates.getOrPut(entry.id) { SerialGate() }
        jobs[entry.id] = viewModelScope.launch {
            old?.cancelAndJoin() // never two writers on the same tmp files
            if (!guard.isCurrent(gen)) return@launch
            gate.run { // serializes even if an earlier cancelled task is still unwinding
            try {
                var lastF = -1f; var lastMs = 0L
                val result = downloadPackage(ctx.cacheDir, entry, newTracker(entry.id)) { f, m ->
                    val now = System.currentTimeMillis()
                    if (!shouldEmitProgress(lastF, lastMs, f, now)) return@downloadPackage
                    lastF = f; lastMs = now
                    withContext(Dispatchers.Main) {
                        if (guard.isCurrent(gen))
                            downloads[entry.id] = DlState(busy = true, fraction = f, msg = m)
                    }
                }
                if (!guard.isCurrent(gen)) return@run
                when (result) {
                    is DlResult.Failed -> downloads[entry.id] = DlState(msg = result.message)
                    is DlResult.Ready -> {
                        val info = withContext(Dispatchers.IO) { archiveInfo(ctx, result.apk) }
                        if (!guard.isCurrent(gen)) return@run
                        if (info == null || !verifyPackage(entry.id, info.first, info.second)) {
                            withContext(Dispatchers.IO) { result.apk.parentFile?.deleteRecursively() }
                            downloads[entry.id] = DlState(msg = "安装包包名或签名对不上，已拒绝安装并清掉文件，请重新下载。")
                        } else if (Foreground.isForeground) {
                            val err = openInstaller(ctx, result.apk)
                            downloads[entry.id] = DlState(
                                msg = err ?: "已打开系统安装，装完回来自动检测。",
                                readyApk = if (err != null) result.apk.absolutePath else null,
                                installOpened = err == null, readySha256 = entry.sha256)
                        } else {
                            downloads[entry.id] = DlState(msg = "下载完成，点「继续安装」。",
                                readyApk = result.apk.absolutePath, readySha256 = entry.sha256)
                        }
                    }
                }
            } catch (e: CancellationException) {
                if (guard.isCurrent(gen))
                    downloads[entry.id] = DlState(msg = "已取消下载，已下载的块会保留。", cancelled = true)
                throw e
            }
            }
        }
    }

    fun cancelDownload(id: String) {
        if (jobs[id]?.isActive != true) return // never wipe a ready/finished state
        dlGuards[id]?.next() // invalidate the running task so late writes cannot revive state
        disconnectTracker(id) // blocking socket read ignores coroutine cancellation
        jobs[id]?.cancel()
        // Reflect cancellation immediately so the user can restart at once; the new
        // task cancelAndJoins this one and the guard stops late state writes.
        downloads[id] = DlState(msg = "已取消下载，已下载的块会保留。", cancelled = true)
    }

    fun installReady(id: String) {
        val st = downloads[id] ?: return
        val path = st.readyApk ?: return
        if (st.busy) return
        val guard = dlGuards.getOrPut(id) { GenerationGuard() }
        val gen = guard.next() // a newer download/cancel invalidates this verify
        downloads[id] = st.copy(busy = true, msg = "正在校验安装包…")
        viewModelScope.launch {
            // Re-verify before handing to the installer: the cached file may have
            // been replaced or corrupted since it was downloaded.
            val ok = withContext(Dispatchers.IO) {
                val f = File(path)
                f.exists() && readyHashOk(st.readySha256,
                    runCatching { sha256Hex(f) }.getOrNull())
            }
            if (!guard.isCurrent(gen)) return@launch
            if (!ok) {
                withContext(Dispatchers.IO) { File(path).delete() }
                downloads[id] = DlState(msg = "安装包校验没通过或文件已不在了，请重新下载。")
                return@launch
            }
            val err = openInstaller(ctx, File(path))
            downloads[id] = DlState(msg = err ?: "已打开系统安装，装完回来自动检测。",
                readyApk = if (err != null) path else null, installOpened = err == null,
                readySha256 = st.readySha256)
        }
    }

    /** Ids whose cache must not be cleaned: downloading/verifying, or holding a ready APK. */
    fun busyIds(): Set<String> = jobs.filterValues { it.isActive }.keys +
        downloads.filterValues { it.busy || it.readyApk != null }.keys

    // ---- sibling open-source apps: in-app download, same as home cards (boss order) ----
    fun openAppKey(app: OpenApp) = "openapp-" + app.id

    fun startOpenAppDownload(app: OpenApp) {
        val key = openAppKey(app)
        if (app.abi != null && app.abi !in android.os.Build.SUPPORTED_ABIS.toList()) {
            downloads[key] = DlState(msg = "这台手机不支持 ${app.abi}，装不了 ${app.name}。"); return
        }
        val guard = dlGuards.getOrPut(key) { GenerationGuard() }
        val gen = guard.next()
        val old = jobs[key]
        downloads[key] = DlState(busy = true, msg = "正在确认最新正式版…")
        val gate = dlGates.getOrPut(key) { SerialGate() }
        jobs[key] = viewModelScope.launch {
            old?.cancelAndJoin()
            if (!guard.isCurrent(gen)) return@launch
            gate.run {
            try {
                // Dynamic entry: resolve the latest formal release (url/size/hash)
                // at download time; any failure falls back to the pinned values,
                // so a sibling release never leaves this app a version behind.
                val tracker = newTracker(key)
                val resolved = withContext(Dispatchers.IO) {
                    runCatching {
                        parseOpenAppLatest(app, fetchTextTracked(openAppLatestApiUrl(app), tracker))
                    }.getOrNull()
                }
                val fallbackNote = if (resolved == null)
                    "未能确认最新正式版，按已知正式版处理。" else ""
                val resolvedApp = resolved ?: app
                if (!guard.isCurrent(gen)) return@run
                val installed = runCatching {
                    ctx.packageManager.getPackageInfo(resolvedApp.pkg, 0).versionName }.getOrNull()
                if (installed != null && compareVersion(installed, resolvedApp.version) >= 0) {
                    if (downloads[key]?.readyApk == null) withContext(Dispatchers.IO) {
                        File(File(ctx.cacheDir, "openapps"), resolvedApp.id + ".apk").delete()
                        File(File(ctx.cacheDir, "openapps"), resolvedApp.id + ".apk.tmp").delete()
                    }
                    downloads[key] = DlState(
                        msg = fallbackNote + "已装 ${resolvedApp.name} $installed" + if (fallbackNote.isEmpty()) "，已是最新正式版。" else "。", cancelled = true)
                    return@run
                }
                // Snapshot the protected set on the main thread: jobs/downloads are
                // plain maps and must never be read from an IO thread.
                val protectedNames = OPEN_APPS.filter { other ->
                    val k = openAppKey(other); val st = downloads[k]
                    jobs[k]?.isActive == true || st?.busy == true || st?.readyApk != null
                }.flatMap { listOf(it.id + ".apk", it.id + ".apk.tmp") }.toSet()
                val dst = File(File(ctx.cacheDir, "openapps"), resolvedApp.id + ".apk")
                withContext(Dispatchers.IO) {
                    cleanupOpenAppCache(dst.parentFile!!, dst, protectedNames)
                }
                var lastF = -1f; var lastMs = 0L
                val result = downloadSingle(dst, listOf(resolvedApp.downloadUrl), resolvedApp.size,
                    resolvedApp.sha256, label = resolvedApp.name, tracker = tracker) { f, m ->
                    val now = System.currentTimeMillis()
                    if (!shouldEmitProgress(lastF, lastMs, f, now)) return@downloadSingle
                    lastF = f; lastMs = now
                    withContext(Dispatchers.Main) {
                        if (guard.isCurrent(gen))
                            downloads[key] = DlState(busy = true, fraction = f, msg = fallbackNote + m)
                    }
                }
                if (!guard.isCurrent(gen)) return@run
                when (result) {
                    is DlResult.Failed -> downloads[key] = DlState(msg = fallbackNote + result.message)
                    is DlResult.Ready -> {
                        val info = withContext(Dispatchers.IO) { archiveInfo(ctx, result.apk) }
                        if (!guard.isCurrent(gen)) return@run
                        if (info == null || !verifyOpenApp(resolvedApp, info.first, info.second)) {
                            withContext(Dispatchers.IO) { result.apk.delete() }
                            downloads[key] = DlState(msg = "安装包包名或签名对不上，已拒绝安装并清掉文件，请重新下载。")
                        } else if (Foreground.isForeground) {
                            val err = openInstaller(ctx, result.apk)
                            downloads[key] = DlState(
                                msg = fallbackNote + (err ?: "已打开系统安装，装完回来即可。"),
                                readyApk = if (err != null) result.apk.absolutePath else null,
                                installOpened = err == null, readySha256 = resolvedApp.sha256)
                        } else {
                            downloads[key] = DlState(msg = fallbackNote + "下载完成，点「继续安装」。",
                                readyApk = result.apk.absolutePath, readySha256 = resolvedApp.sha256)
                        }
                    }
                }
            } catch (e: CancellationException) {
                if (guard.isCurrent(gen))
                    downloads[key] = DlState(msg = "已取消下载，已下载部分会保留续传。", cancelled = true)
                throw e
            }
            }
        }
    }

    fun cancelOpenAppDownload(app: OpenApp) {
        val key = openAppKey(app)
        if (jobs[key]?.isActive != true) return
        dlGuards[key]?.next()
        disconnectTracker(key)
        jobs[key]?.cancel()
        downloads[key] = DlState(msg = "已取消下载，已下载部分会保留续传。", cancelled = true)
    }

    fun redownloadOpenApp(app: OpenApp) {
        val key = openAppKey(app)
        if (jobs[key]?.isActive == true) return // never delete files under a running task
        downloads[key] = DlState(busy = true, msg = "准备重新下载…")
        viewModelScope.launch {
            withContext(Dispatchers.IO) { // file deletion never runs on the main thread
                File(File(ctx.cacheDir, "openapps"), app.id + ".apk").delete()
                File(File(ctx.cacheDir, "openapps"), app.id + ".apk.tmp").delete()
            }
            downloads[key] = DlState()
            startOpenAppDownload(app)
        }
    }

    // ---- self update ----
    private fun autoCheckUpdate() {
        if (autoCheckedThisLaunch) return; autoCheckedThisLaunch = true
        val now = System.currentTimeMillis()
        if (!shouldAutoCheck(prefs.getLong("last_update_check", 0), 0, now)) return
        checkUpdate(auto = true)
    }

    /**
     * Race all update sources (mirror index on the three jsDelivr hosts + raw, plus
     * GitHub API) instead of awaiting every one: once the first valid result lands, wait
     * at most 3s more for a higher version, then cancel the rest and disconnect their
     * sockets (cancellation alone cannot interrupt a blocking read). Highest version
     * wins, so a stale edge cache on one host cannot hide a newer release; ties prefer
     * more download urls. Overall cap 20s so a dead network cannot hang the check.
     * Connections register with the tracker before their blocking read, so none can
     * slip past the disconnect sweep; the sweep itself runs on IO, never the main thread.
     */
    private suspend fun fetchLatest(): ReleaseInfo? = coroutineScope {
        val t = System.currentTimeMillis()
        val tracker = ConnTracker<HttpURLConnection> { it.disconnect() }
        val results = Channel<ReleaseInfo?>(Channel.UNLIMITED)
        val urls = UPDATE_INDEX_URLS.map { "$it?t=$t" } +
            "https://api.github.com/repos/15482105zl-wq/DustGo/releases/latest"
        val jobs = urls.mapIndexed { i, u ->
            async(Dispatchers.IO) {
                val info = runCatching {
                    val text = fetchTextTracked(u, tracker)
                    if (i < UPDATE_INDEX_URLS.size) parseUpdateIndex(text) else parseRelease(text)
                }.getOrNull()
                results.trySend(info)
            }
        }
        val found = mutableListOf<ReleaseInfo>()
        var remaining = jobs.size
        try {
            withTimeoutOrNull(20_000) {
                while (remaining > 0) {
                    val r = if (found.isEmpty()) results.receive()
                            else withTimeoutOrNull(3_000) { results.receive() } ?: break
                    remaining--
                    if (r != null) found.add(r)
                }
            }
        } finally {
            jobs.forEach { it.cancel() }
            results.close()
            withContext(NonCancellable + Dispatchers.IO) { tracker.closeAndDisconnectAll() }
        }
        pickLatestRelease(found)
    }

    private fun applyLatest(info: ReleaseInfo, auto: Boolean) {
        prefs.edit().putLong("last_update_check", System.currentTimeMillis()).apply()
        if (compareVersion(info.version, BuildConfig.VERSION_NAME) > 0) {
            updateInfo = info
            prefs.edit().putString("known_latest", info.version).apply()
            val dismissed = prefs.getString("dismissed_update", "") == info.version
            if (!auto) updateMsg = "有新版本 ${info.version}（当前 ${BuildConfig.VERSION_NAME}），点「立即更新」在应用内下载安装。"
            if (shouldShowUpdateDialog(auto, dismissed, snoozedThisLaunch)) showUpdateDialog = true
        } else {
            updateInfo = null; showUpdateDialog = false
            prefs.edit().remove("known_latest").apply()
            if (!auto) updateMsg = "已是最新版本 ${BuildConfig.VERSION_NAME}。"
        }
    }

    fun checkUpdate(auto: Boolean = false) {
        if (updateChecking || updateDownloading) return
        updateChecking = true; if (!auto) updateMsg = "正在检查更新…"
        checkJob = viewModelScope.launch {
            try {
                val info = fetchLatest()
                updateChecking = false
                if (info == null) {
                    if (!auto) updateMsg = "检查更新失败，请检查网络后重试。"
                    return@launch
                }
                applyLatest(info, auto)
            } catch (e: CancellationException) {
                updateChecking = false; throw e
            }
        }
    }

    fun dismissUpdateDialog(neverThisVersion: Boolean) {
        showUpdateDialog = false
        if (!neverThisVersion) snoozedThisLaunch = true // 稍后提示: quiet until next launch
        if (neverThisVersion) updateInfo?.let {
            prefs.edit().putString("dismissed_update", it.version).apply() }
    }

    fun startSelfUpdate() {
        val info = updateInfo ?: return
        if (updateDownloading) return
        val gen = updateGuard.next()
        val old = updateJob
        showUpdateDialog = false; updateDownloading = true; updateFraction = 0f
        updateMsg = "正在下载新版 ${info.version}…"
        updateJob = viewModelScope.launch {
            old?.cancelAndJoin()
            if (!updateGuard.isCurrent(gen)) return@launch
            updateGate.run { // one self-update writer at a time, cancel+restart safe
            try {
                // Known version restored from prefs has no APK urls: fetch first, then download.
                var cur = info
                if (updateAction(cur, BuildConfig.VERSION_NAME) == UpdateAction.FETCH_THEN_DOWNLOAD) {
                    updateMsg = "正在获取新版下载地址…"
                    checkJob?.cancelAndJoin()
                    val fresh = fetchLatest()
                    if (!updateGuard.isCurrent(gen)) return@run
                    if (fresh == null || fresh.apkUrls.isEmpty() ||
                        compareVersion(fresh.version, BuildConfig.VERSION_NAME) <= 0) {
                        updateDownloading = false
                        updateMsg = "获取新版下载地址失败，请检查网络后重试。"
                        return@run
                    }
                    applyLatest(fresh, auto = true); showUpdateDialog = false
                    cur = fresh
                    updateMsg = "正在下载新版 ${cur.version}…"
                }
                val dst = File(File(ctx.cacheDir, "updates"), "DustGo-${cur.version}.apk")
                when (val result = downloadSingle(dst, cur.apkUrls, cur.apkSize, cur.apkSha256,
                    tracker = newTracker("selfupdate")) { f, m ->
                    withContext(Dispatchers.Main) {
                        if (updateGuard.isCurrent(gen)) { updateFraction = f; updateMsg = m }
                    } }) {
                    is DlResult.Failed -> if (updateGuard.isCurrent(gen)) {
                        updateDownloading = false; updateMsg = result.message }
                    is DlResult.Ready -> {
                        val arch = withContext(Dispatchers.IO) { archiveInfo(ctx, result.apk) }
                        val own = withContext(Dispatchers.IO) { ownCerts(ctx) }
                        if (!updateGuard.isCurrent(gen)) return@run
                        updateDownloading = false
                        if (arch == null || !verifySelfUpdate(arch.first, arch.second, own)) {
                            withContext(Dispatchers.IO) { result.apk.delete() }
                            updateMsg = "新版安装包包名或签名对不上，已拒绝安装，请稍后重试。"
                        } else if (Foreground.isForeground) {
                            val err = openInstaller(ctx, result.apk)
                            updateMsg = err ?: "已打开系统安装，装完即是新版。"
                            updateReadyApk = if (err != null) result.apk.absolutePath else null
                            updateReadySha256 = cur.apkSha256
                        } else {
                            updateMsg = "新版下载完成，点「继续安装」。"
                            updateReadyApk = result.apk.absolutePath
                            updateReadySha256 = cur.apkSha256
                        }
                    }
                }
            } catch (e: CancellationException) {
                if (updateGuard.isCurrent(gen)) {
                    updateDownloading = false; updateMsg = "已取消下载新版。"
                }
                throw e
            }
            }
        }
    }

    fun cancelSelfUpdate() {
        if (!updateDownloading) return
        updateGuard.next() // invalidate the running task so late writes cannot revive state
        disconnectTracker("selfupdate")
        updateJob?.cancel()
        updateDownloading = false; updateMsg = "已取消下载新版。"
    }

    fun installUpdateReady() {
        val path = updateReadyApk ?: return
        val sha = updateReadySha256
        val gen = updateGuard.next()
        updateMsg = "正在校验新版安装包…"
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) {
                val f = File(path)
                if (!f.exists() || !readyHashOk(sha, runCatching { sha256Hex(f) }.getOrNull()))
                    false
                else {
                    val arch = archiveInfo(ctx, f); val own = ownCerts(ctx)
                    arch != null && verifySelfUpdate(arch.first, arch.second, own)
                }
            }
            if (!updateGuard.isCurrent(gen)) return@launch
            if (!ok) {
                withContext(Dispatchers.IO) { File(path).delete() }
                updateReadyApk = null; updateReadySha256 = ""
                updateMsg = "新版安装包校验没通过或文件已不在了，请重新下载。"; return@launch
            }
            val err = openInstaller(ctx, File(path))
            updateMsg = err ?: "已打开系统安装，装完即是新版。"
            if (err == null) { updateReadyApk = null; updateReadySha256 = "" }
        }
    }
}
