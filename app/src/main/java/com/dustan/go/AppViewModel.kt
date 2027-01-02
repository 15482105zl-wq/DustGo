package com.dustan.go

import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.HttpURLConnection

/** True while the activity is in foreground; set from MainActivity onResume/onPause. */
object Foreground { @Volatile var isForeground = false }

data class DlState(val busy: Boolean = false, val fraction: Float = 0f, val msg: String = "",
                   val readyApk: String? = null, val installOpened: Boolean = false,
                   val cancelled: Boolean = false, val readySha256: String = "",
                   val readyVersion: String = "",
                   // Version a busy download is actually fetching (dynamic latest
                   // once resolved); blank while still resolving = unknown, so a
                   // refresh finding the pinned build installed must not cancel it.
                   val targetVersion: String = "", val targetSize: Long = 0L,
                   // Fallback note that must survive a refresh clearing busy
                   // (dynamic latest unconfirmed + pinned already installed).
                   val note: String = "")

enum class ConfigState { LOADING, OK, FAILED }

/** runCatching that never swallows coroutine cancellation. */
private inline fun <T> runCatchingNC(block: () -> T): Result<T> =
    try { Result.success(block()) }
    catch (e: CancellationException) { throw e }
    catch (e: Throwable) { Result.failure(e) }

/**
 * Holds download + config + update state across tab switches and rotation.
 * Long downloads run in viewModelScope (application process); valid chunks persist on disk,
 * so process death resumes from held chunks. No foreground service / WorkManager (see report).
 * Restarting a download cancelAndJoins the old job first and a GenerationGuard stops the
 * old task from overwriting the new task's state.
 *
 * Threading: [jobs]/[downloads] are plain maps. Every write goes through [setDl] /
 * [registerJob] under [stateLock], and every snapshot ([busyIds], protected names) is
 * taken under the same lock — normally on the main thread — so IO cleanup can re-check
 * the protected set per file without ever iterating a map another thread is mutating.
 */
class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val ctx: Context get() = getApplication()
    private val prefs = app.getSharedPreferences("dustgo", Context.MODE_PRIVATE)

    var entries by mutableStateOf<List<PkgEntry>>(emptyList()); private set
    var configState by mutableStateOf(ConfigState.LOADING); private set
    private var configJob: Job? = null
    @Volatile private var configGen = 0
    @Volatile private var configTracker: ConnTracker<HttpURLConnection>? = null
    val downloads = mutableStateMapOf<String, DlState>()
    private val stateLock = Any()
    private val jobs = mutableMapOf<String, Job>()
    private val dlGuards = mutableMapOf<String, GenerationGuard>()
    private val dlGates = mutableMapOf<String, SerialGate>() // one writer per package, cancel+restart safe
    private val dlTrackers = mutableMapOf<String, ConnTracker<HttpURLConnection>>()

    private fun setDl(key: String, state: DlState) = synchronized(stateLock) { downloads[key] = state }
    private fun dlOf(key: String): DlState? = synchronized(stateLock) { downloads[key] }
    private fun jobOf(key: String): Job? = synchronized(stateLock) { jobs[key] }

    /** Register [job] as the current task for [key]; finished jobs/trackers clean themselves up. */
    private fun registerJob(key: String, job: Job) {
        synchronized(stateLock) { jobs[key] = job }
        job.invokeOnCompletion {
            synchronized(stateLock) { if (jobs[key] === job) jobs.remove(key) }
            // Only drop the tracker if no newer task replaced it meanwhile.
            val stale = synchronized(stateLock) {
                if (jobs[key] == null) dlTrackers.remove(key) else null
            }
            if (stale != null) Thread { stale.closeAndDisconnectAll() }.start()
        }
    }

    private fun newTracker(key: String): ConnTracker<HttpURLConnection> =
        ConnTracker<HttpURLConnection> { it.disconnect() }
            .also { synchronized(stateLock) { dlTrackers[key] = it } }

    private fun disconnectTracker(key: String) {
        val t = synchronized(stateLock) { dlTrackers.remove(key) } ?: return
        Thread { t.closeAndDisconnectAll() }.start() // disconnect never runs on the main thread
    }

    /** Ids whose cache must not be cleaned: downloading/verifying, or holding a ready APK.
     *  Snapshot under lock; safe to re-read fresh from IO cleanup before each delete. */
    fun busyIds(): Set<String> = synchronized(stateLock) {
        jobs.filterValues { it.isActive }.keys +
            downloads.filterValues { it.busy || it.readyApk != null }.keys
    }

    /** Main-thread entry for UI writes into [downloads] (keeps every write under the lock). */
    fun setDownloadMsg(id: String, msg: String) = setDl(id, DlState(msg = msg))

    /** Clear a stale download message, only if it is still the one shown. */
    fun clearDownloadMsg(id: String, expected: String) {
        val st = dlOf(id) ?: return
        if (st.msg == expected && !st.busy && st.readyApk == null)
            setDl(id, st.copy(msg = ""))
    }

    fun clearUpdateMsg(expected: String) {
        if (updateMsg == expected && !updateBusy && updateReadyApk == null) updateMsg = ""
    }

    // ---- open-source dialog visibility (installer must not pop up after it closes) ----
    var openAppsDialogOpen by mutableStateOf(false); private set
    private var openAppResolveJobs: List<Job> = emptyList()
    fun onOpenAppsDialogVisibility(open: Boolean) {
        openAppsDialogOpen = open
        if (!open) { openAppResolveJobs.forEach { it.cancel() }; openAppResolveJobs = emptyList() }
    }

    /**
     * Dialog open: resolve each sibling's latest formal build (mirror first,
     * GitHub in parallel) so the card shows name + version, or the pinned
     * fallback note when neither answers — same as DustOra. Never touches a
     * busy/ready download state.
     */
    fun resolveOpenAppVersions() {
        if (openAppResolveJobs.any { it.isActive }) return
        openAppResolveJobs = OPEN_APPS.map { app ->
            viewModelScope.launch {
                val key = openAppKey(app)
                val before = dlOf(key)
                if (before?.busy == true || before?.readyApk != null) return@launch
                val tracker = ConnTracker<HttpURLConnection> { it.disconnect() }
                try {
                    val resolved = withContext(Dispatchers.IO) {
                        val m = async { runCatchingNC { fetchOpenAppMirror(app, tracker) }.getOrNull() }
                        val g = async { runCatchingNC {
                            parseOpenAppLatest(app,
                                fetchTextTracked(openAppLatestApiUrl(app), tracker))
                        }.getOrNull() }
                        pickOpenAppResolved(m.await(), g.await())
                    }
                    val cur = dlOf(key)
                    if (cur?.busy == true || cur?.readyApk != null) return@launch
                    val note = if (resolved == null)
                        "未能确认最新版，以下为内置的正式版 ${app.version}，可下载安装。" else ""
                    setDl(key, (cur ?: DlState()).copy(
                        targetVersion = (resolved ?: app).version,
                        targetSize = (resolved ?: app).size, note = note))
                } catch (e: CancellationException) {
                    Thread { tracker.closeAndDisconnectAll() }.start(); throw e
                }
            }
        }
    }

    // ---- update ----
    var updateInfo by mutableStateOf<ReleaseInfo?>(null); private set
    @Volatile private var updateInfoAtMs = 0L // 0 = restored from prefs / stale, refresh before downloading
    var showUpdateDialog by mutableStateOf(false); private set
    var updateMsg by mutableStateOf(""); private set
    var updateChecking by mutableStateOf(false); private set
    var updateDownloading by mutableStateOf(false); private set
    var updateInstalling by mutableStateOf(false); private set // verifying a ready APK, cancellable
    val updateBusy: Boolean get() = updateChecking || updateDownloading || updateInstalling
    var updateFraction by mutableStateOf(0f); private set
    var updateReadyApk by mutableStateOf<String?>(null); private set
    // Read from IO cleanup as well as the main thread: volatile, never a stale copy.
    @Volatile private var updateReadySha256 = ""
    @Volatile private var updateReadyVersion = ""
    private var updateJob: Job? = null
    private var checkJob: Job? = null
    @Volatile private var checkGen = 0 // invalidates a check superseded by download/install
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

    override fun onCleared() {
        // Activity finished for good: cancel everything and disconnect every socket so no
        // orphan thread keeps writing files a fresh ViewModel might also write.
        configGen++; updateGuard.next()
        synchronized(stateLock) { dlGuards.values.forEach { it.next() } }
        configJob?.cancel(); checkJob?.cancel(); updateJob?.cancel()
        // Config fetch runs detached on blocking sockets: cancel alone cannot
        // stop it, disconnect its tracker so no wandering thread outlives us.
        val cfgTracker = configTracker; configTracker = null
        if (cfgTracker != null) Thread { cfgTracker.closeAndDisconnectAll() }.start()
        val allJobs: List<Job>
        val allTrackers: List<ConnTracker<HttpURLConnection>>
        synchronized(stateLock) {
            allJobs = jobs.values.toList(); jobs.clear()
            allTrackers = dlTrackers.values.toList(); dlTrackers.clear()
        }
        allJobs.forEach { it.cancel() }
        if (allTrackers.isNotEmpty())
            Thread { allTrackers.forEach { it.closeAndDisconnectAll() } }.start()
        super.onCleared()
    }

    fun loadConfig() {
        if (configJob?.isActive == true) return
        configState = ConfigState.LOADING
        val gen = ++configGen
        // Fresh tracker per attempt; every config socket registers with it, so
        // the total timeout and onCleared can disconnect them for real.
        val tracker = ConnTracker<HttpURLConnection> { it.disconnect() }
        configTracker = tracker
        configJob = viewModelScope.launch {
            // Total cap: a slow-drip source must not leave the list LOADING forever.
            // fetchConfig blocks on sockets and ignores cancellation, so it runs
            // detached; on timeout the tracker disconnects its sockets. That
            // kills a blocking read, but a thread still in DNS/connect may
            // linger until its socket timeout — it can start no new hop (the
            // tracker is closed) and the generation guard drops any late
            // result, while the UI fails over to FAILED/retry at once.
            val deferred = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                .async { runCatchingNC { fetchConfig(CONFIG_URLS, tracker = tracker) } }
            val r = withTimeoutOrNull(30_000) { deferred.await() }
            if (gen != configGen) return@launch
            when {
                r == null -> {
                    deferred.cancel()
                    Thread { tracker.closeAndDisconnectAll() }.start()
                    configState = ConfigState.FAILED
                }
                r.isSuccess -> { entries = r.getOrThrow(); configState = ConfigState.OK }
                else -> configState = ConfigState.FAILED
            }
        }.also { job -> job.invokeOnCompletion {
            if (configJob === job) configJob = null
            // Load ended: drop the reference (a later onCleared must not
            // chase a dead tracker) and close it — every exit (timeout /
            // success / failure / onCleared cancel) disconnects its sockets,
            // so no config socket outlives this load attempt.
            if (configTracker === tracker) configTracker = null
            Thread { tracker.closeAndDisconnectAll() }.start()
        } }
    }

    private fun installedInfoIo(pkg: String): InstalledInfo? = try {
        val info = ctx.packageManager.getPackageInfo(pkg,
            PackageManager.GET_SIGNING_CERTIFICATES)
        InstalledInfo(info.versionName, info.applicationInfo?.enabled ?: true,
            currentCertHashes(info.signingInfo))
    } catch (e: PackageManager.NameNotFoundException) { null }

    /** Installed version only when the signer is the pinned one; a fake
     *  same-package build never counts as 已装. Call on IO. */
    private fun installedVersionSigned(app: OpenApp): String? {
        val info = installedInfoIo(app.pkg) ?: return null
        return info.version?.takeIf { verifyOpenApp(app, app.pkg, info.certSha256) }
    }

    /** True when component [id] is already installed OK (checked on IO) — beats ready/busy. */
    private suspend fun componentInstalledOk(id: String): Boolean {
        val comp = COMPONENTS.firstOrNull { it.id == id } ?: return false
        val sdk = Build.VERSION.SDK_INT
        val recommended = pickEntry(entries, id, sdk)?.version
        val info = withContext(Dispatchers.IO) { installedInfoIo(comp.pkg) }
        return evaluate(id, info, sdk, recommended).first == Status.OK
    }

    /**
     * UI reports components now installed OK (resume / periodic refresh): any ready APK or
     * in-flight download for them is obsolete — cancel it and clear ready so the card can
     * only show 已装好, never 继续安装 an old package over a good install.
     */
    fun onComponentsInstalledOk(okIds: Set<String>) {
        okIds.forEach { id ->
            val st = dlOf(id) ?: return@forEach
            if (!st.busy && st.readyApk == null && !st.installOpened) return@forEach
            dlGuards[id]?.next()
            disconnectTracker(id)
            jobOf(id)?.cancel()
            setDl(id, DlState())
        }
    }

    fun startDownload(entry: PkgEntry) {
        if (dlOf(entry.id)?.busy == true) return // extreme double-tap: one writer
        val guard = dlGuards.getOrPut(entry.id) { GenerationGuard() }
        val gen = guard.next()
        val old = jobOf(entry.id)
        setDl(entry.id, DlState(busy = true, msg = "准备下载…"))
        val gate = dlGates.getOrPut(entry.id) { SerialGate() }
        val job = viewModelScope.launch {
            val self = currentCoroutineContext()[Job]
            if (old != null && old !== self) old.cancelAndJoin() // never two writers on the same tmp files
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
                            setDl(entry.id, DlState(busy = true, fraction = f, msg = m))
                    }
                }
                if (!guard.isCurrent(gen)) return@run
                when (result) {
                    is DlResult.Failed -> setDl(entry.id, DlState(msg = result.message))
                    is DlResult.Ready -> {
                        val info = withContext(Dispatchers.IO) { archiveInfo(ctx, result.apk) }
                        if (!guard.isCurrent(gen)) return@run
                        when {
                            info == null || !verifyPackage(entry.id, info.first, info.second) -> {
                                withContext(Dispatchers.IO) {
                                    result.apk.parentFile?.let {
                                        safeDeleteRecursively(it, File(ctx.cacheDir, "pkgs")) } }
                                setDl(entry.id, DlState(msg = "安装包包名或签名对不上，已拒绝安装并清掉文件，请重新下载。"))
                            }
                            // Installed (maybe externally) while downloading: 已装好 wins,
                            // no installer, no ready left behind.
                            componentInstalledOk(entry.id) -> setDl(entry.id, DlState())
                            Foreground.isForeground -> {
                                val err = openInstaller(ctx, result.apk)
                                setDl(entry.id, DlState(
                                    msg = err ?: "已打开系统安装，装完回来自动检测。",
                                    readyApk = if (err != null) result.apk.absolutePath else null,
                                    installOpened = err == null, readySha256 = entry.sha256,
                                    readyVersion = entry.version))
                            }
                            else -> setDl(entry.id, DlState(msg = "下载完成，点「继续安装」。",
                                readyApk = result.apk.absolutePath, readySha256 = entry.sha256,
                                readyVersion = entry.version))
                        }
                    }
                }
            } catch (e: CancellationException) {
                if (guard.isCurrent(gen))
                    setDl(entry.id, DlState(msg = "已取消下载，已下载的块会保留。", cancelled = true))
                throw e
            }
            }
        }
        registerJob(entry.id, job)
    }

    fun cancelDownload(id: String, cancelledMsg: String = "已取消，已下载的块会保留。") {
        // Busy covers download, installReady verify and redownload-delete alike: all three
        // register their job, so cancel is never a dead button.
        if (jobOf(id)?.isActive != true && dlOf(id)?.busy != true) return
        dlGuards[id]?.next() // invalidate the running task so late writes cannot revive state
        disconnectTracker(id) // blocking socket read ignores coroutine cancellation
        jobOf(id)?.cancel()
        // Reflect cancellation immediately so the user can restart at once; the new
        // task cancelAndJoins this one and the guard stops late state writes.
        val st = dlOf(id)
        setDl(id, DlState(msg = cancelledMsg, cancelled = true,
            readyApk = st?.readyApk, readySha256 = st?.readySha256 ?: "",
            readyVersion = st?.readyVersion ?: "",
            targetVersion = st?.targetVersion ?: "", targetSize = st?.targetSize ?: 0L,
            note = st?.note ?: ""))
    }

    fun installReady(id: String) {
        val st = dlOf(id) ?: return
        val path = st.readyApk ?: return
        if (st.busy) return
        val guard = dlGuards.getOrPut(id) { GenerationGuard() }
        val gen = guard.next() // a newer download/cancel invalidates this verify
        setDl(id, st.copy(busy = true, msg = "正在校验安装包…"))
        val job = viewModelScope.launch {
            try {
                // Already installed OK (e.g. installed externally): clear ready, don't
                // offer to install the old package over it.
                val openApp = OPEN_APPS.firstOrNull { openAppKey(it) == id }
                val alreadyOk = when {
                    openApp != null -> {
                        val v = withContext(Dispatchers.IO) { installedVersionSigned(openApp) }
                        v != null && compareVersion(v, st.readyVersion.ifBlank { openApp.version }) >= 0
                    }
                    else -> componentInstalledOk(id)
                }
                if (!guard.isCurrent(gen)) return@launch
                if (alreadyOk) { setDl(id, DlState()); return@launch }
                // Re-verify before handing to the installer: the cached file may have
                // been replaced or corrupted since it was downloaded.
                val ok = withContext(Dispatchers.IO) {
                    val f = File(path)
                    f.exists() && readyHashOk(st.readySha256,
                        runCatchingNC { sha256Hex(f) }.getOrNull())
                }
                if (!guard.isCurrent(gen)) return@launch
                if (!ok) {
                    withContext(Dispatchers.IO) { File(path).delete() }
                    if (guard.isCurrent(gen))
                        setDl(id, DlState(msg = "安装包校验没通过或文件已不在了，请重新下载。"))
                    return@launch
                }
                // Verify finished after the dialog closed / app backgrounded:
                // never pop a surprise installer, keep ready for 继续安装.
                val openAppGate = OPEN_APPS.any { openAppKey(it) == id }
                if (!canPopInstaller(Foreground.isForeground, openAppGate, openAppsDialogOpen)) {
                    setDl(id, DlState(msg = if (openAppGate) "下载完成，点「安装」继续。" else "下载完成，点「继续安装」。",
                        readyApk = path, readySha256 = st.readySha256,
                        readyVersion = st.readyVersion,
                        targetVersion = st.targetVersion, targetSize = st.targetSize, note = st.note))
                    return@launch
                }
                val err = openInstaller(ctx, File(path))
                setDl(id, DlState(msg = err ?: "已打开系统安装，装完回来自动检测。",
                    readyApk = if (err != null) path else null, installOpened = err == null,
                    readySha256 = st.readySha256, readyVersion = st.readyVersion))
            } catch (e: CancellationException) {
                if (guard.isCurrent(gen))
                    setDl(id, DlState(msg = "已取消校验。", cancelled = true,
                        readyApk = path, readySha256 = st.readySha256,
                        readyVersion = st.readyVersion))
                throw e
            }
        }
        registerJob(id, job) // registered: 取消下载 can stop the verify phase too
    }

    // ---- sibling open-source apps: in-app download, same as home cards (boss order) ----
    fun openAppKey(app: OpenApp) = "openapp-" + app.id

    /** Protected sibling-cache file names, snapshot under lock (safe from any thread). */
    private fun protectedOpenAppNames(): Set<String> = synchronized(stateLock) {
        OPEN_APPS.filter { other ->
            val k = openAppKey(other); val st = downloads[k]
            jobs[k]?.isActive == true || st?.busy == true || st?.readyApk != null
        }.flatMap { openAppCacheNames(it.id) }.toSet()
    }

    /**
     * Drop stale sibling cache files, re-checking the protected set immediately before
     * each delete: a sibling download that started after the first snapshot must never
     * have its file deleted from under it.
     */
    private fun cleanupOpenAppCacheRechecked(dir: File) {
        // Protected set re-read fresh before every delete (supplier), sidecars
        // of live partials kept: see cleanupOpenAppCache.
        cleanupOpenAppCache(dir, keep = null, protectedNames = { protectedOpenAppNames() })
    }

    /** Clear a sibling app's ready/busy state once it is installed at/above the ready version. */
    fun onOpenAppInstalled(app: OpenApp, installed: String?) {
        if (installed == null) return
        val key = openAppKey(app)
        val st = dlOf(key) ?: return
        if (!st.busy && st.readyApk == null && !st.installOpened) return
        // Installed == pinned must not cancel a busy download of a newer
        // dynamic release (target unknown while resolving, or above installed).
        if (!shouldClearOpenAppForInstalled(installed, st.busy, st.readyVersion,
                st.targetVersion, app.version)) return
        dlGuards[key]?.next()
        disconnectTracker(key)
        jobOf(key)?.cancel()
        // Keep the fallback note visible: installed == pinned while the
        // dynamic latest could not be confirmed must not silently clear.
        setDl(key, if (st.note.isNotBlank())
            DlState(msg = st.note + "已装 ${app.name} $installed。", cancelled = true)
            else DlState())
    }

    /** Ids of sibling apps currently downloading/verifying (dialog single-flight gate). */
    fun busyOpenAppIds(): Set<String> = synchronized(stateLock) {
        OPEN_APPS.filter { downloads[openAppKey(it)]?.busy == true }.map { it.id }.toSet()
    }

    fun startOpenAppDownload(app: OpenApp) {
        val key = openAppKey(app)
        if (dlOf(key)?.busy == true) return // extreme double-tap: one writer
        // Same as DustSkip: one open-source download at a time; other
        // apps' buttons are disabled while one is busy.
        if (!canStartOpenAppDownload(app.id, busyOpenAppIds())) {
            val st = dlOf(key)
            setDl(key, (st ?: DlState()).copy(busy = false,
                msg = "正在下载其他应用，请先完成或取消。"))
            return
        }
        if (app.abi != null && app.abi !in Build.SUPPORTED_ABIS.toList()) {
            setDl(key, DlState(msg = "这台手机不支持 ${app.abi}，装不了 ${app.name}。")); return
        }
        val guard = dlGuards.getOrPut(key) { GenerationGuard() }
        val gen = guard.next()
        val old = jobOf(key)
        setDl(key, DlState(busy = true, msg = "正在确认最新正式版…"))
        val gate = dlGates.getOrPut(key) { SerialGate() }
        val job = viewModelScope.launch {
            val self = currentCoroutineContext()[Job]
            if (old != null && old !== self) old.cancelAndJoin()
            if (!guard.isCurrent(gen)) return@launch
            gate.run {
            try {
                // Dynamic entry: resolve the latest formal release (url/size/hash)
                // at download time; any failure falls back to the pinned values,
                // so a sibling release never leaves this app a version behind.
                val tracker = newTracker(key)
                // Domestic mirror index and GitHub latest in parallel, newest
                // wins (mirror on ties — it carries the mirror download data);
                // both failing falls back to the pinned formal build, said plainly.
                val resolved = withContext(Dispatchers.IO) {
                    val mirrorDeferred = async {
                        runCatchingNC { fetchOpenAppMirror(app, tracker) }.getOrNull() }
                    val githubDeferred = async {
                        runCatchingNC {
                            parseOpenAppLatest(app,
                                fetchTextTracked(openAppLatestApiUrl(app), tracker))
                        }.getOrNull() }
                    pickOpenAppResolved(mirrorDeferred.await(), githubDeferred.await())
                }
                val fallbackNote = if (resolved == null)
                    "未能确认最新版，以下为内置的正式版 ${app.version}，可下载安装。" else ""
                val resolvedApp = resolved ?: app
                if (!guard.isCurrent(gen)) return@run
                // Installed check BEFORE publishing targetVersion: while the
                // target is still unknown a refresh cannot cancel us and lose
                // the fallback prompt.
                val installed = withContext(Dispatchers.IO) { installedVersionSigned(resolvedApp) }
                if (installed != null && compareVersion(installed, resolvedApp.version) >= 0) {
                    if (dlOf(key)?.readyApk == null) withContext(Dispatchers.IO) {
                        File(File(ctx.cacheDir, "openapps"), resolvedApp.id + ".apk").delete()
                        File(File(ctx.cacheDir, "openapps"), resolvedApp.id + ".apk.tmp").delete()
                    }
                    setDl(key, DlState(
                        msg = fallbackNote + "已装 ${resolvedApp.name} $installed" + if (fallbackNote.isEmpty()) "，已是最新正式版。" else "。", cancelled = true))
                    return@run
                }
                // Target known now: refresh may only cancel if installed >= it.
                setDl(key, DlState(busy = true, msg = fallbackNote + "准备下载…",
                    targetVersion = resolvedApp.version, targetSize = resolvedApp.size,
                    note = fallbackNote))
                val dst = File(File(ctx.cacheDir, "openapps"), resolvedApp.id + ".apk")
                withContext(Dispatchers.IO) { cleanupOpenAppCacheRechecked(dst.parentFile!!) }
                if (!guard.isCurrent(gen)) return@run
                var lastF = -1f; var lastMs = 0L
                val progress: suspend (Float, String) -> Unit = { f, m ->
                    val now = System.currentTimeMillis()
                    if (shouldEmitProgress(lastF, lastMs, f, now)) {
                    lastF = f; lastMs = now
                    withContext(Dispatchers.Main) {
                        if (guard.isCurrent(gen))
                            setDl(key, DlState(busy = true, fraction = f, msg = fallbackNote + m,
                                targetVersion = resolvedApp.version,
                                targetSize = resolvedApp.size, note = fallbackNote))
                    }
                    }
                }
                // Domestic mirror first (DustOra chunks / Skip+Speak mirror file),
                // GitHub asset as the fallback when the mirror cannot deliver.
                var result = if (resolvedApp.id == "dustora")
                    downloadOpenAppChunks(dst, resolvedApp, tracker, progress)
                else downloadSingle(dst, openAppDownloadUrls(resolvedApp), resolvedApp.size,
                    resolvedApp.sha256, label = resolvedApp.name, tracker = tracker,
                    preserveOrder = true, onProgress = progress)
                if (result is DlResult.Failed && resolvedApp.id == "dustora" &&
                    "存储" !in result.message && guard.isCurrent(gen)) {
                    lastF = -1f; lastMs = 0L
                    result = downloadSingle(dst, listOf(resolvedApp.downloadUrl),
                        resolvedApp.size, resolvedApp.sha256, label = resolvedApp.name,
                        tracker = tracker, preserveOrder = true, onProgress = progress)
                }
                if (!guard.isCurrent(gen)) return@run
                when (result) {
                    is DlResult.Failed -> {
                        // Same as DustSkip: a failed direct download opens the
                        // release page so the user can pick the package there.
                        // Storage failures stay in-app (the release page cannot
                        // fix them); a closed dialog/background never pops a browser.
                        val storageFailure = "存储" in result.message
                        val opened = if (!storageFailure && Foreground.isForeground &&
                            openAppsDialogOpen)
                            openUrl(ctx, openAppReleasePageUrl(resolvedApp)) == null else false
                        setDl(key, DlState(msg = fallbackNote + result.message +
                            if (opened) "已打开发布页，请在里面选安装包。" else "",
                            targetVersion = resolvedApp.version,
                            targetSize = resolvedApp.size, note = fallbackNote))
                    }
                    is DlResult.Ready -> {
                        val info = withContext(Dispatchers.IO) { archiveInfo(ctx, result.apk) }
                        if (!guard.isCurrent(gen)) return@run
                        val nowInstalled = withContext(Dispatchers.IO) {
                            installedVersionSigned(resolvedApp) }
                        if (!guard.isCurrent(gen)) return@run
                        when {
                            info == null || !verifyOpenApp(resolvedApp, info.first, info.second) -> {
                                withContext(Dispatchers.IO) { result.apk.delete() }
                                setDl(key, DlState(msg = "安装包包名或签名对不上，已拒绝安装并清掉文件，请重新下载。"))
                            }
                            nowInstalled != null &&
                                compareVersion(nowInstalled, resolvedApp.version) >= 0 ->
                                setDl(key, DlState()) // 已装好 wins over ready
                            // Only pop the installer while the open-source dialog is
                            // actually open; if the user closed it, stay quiet and let
                            // About show the 外部提示 / 继续安装 instead of a surprise popup.
                            Foreground.isForeground && openAppsDialogOpen -> {
                                val err = openInstaller(ctx, result.apk)
                                setDl(key, DlState(
                                    msg = fallbackNote + (err ?: "已打开系统安装，装完回来即可。"),
                                    readyApk = if (err != null) result.apk.absolutePath else null,
                                    installOpened = err == null, readySha256 = resolvedApp.sha256,
                                    readyVersion = resolvedApp.version,
                                    targetVersion = resolvedApp.version,
                                    targetSize = resolvedApp.size, note = fallbackNote))
                            }
                            else -> setDl(key, DlState(
                                msg = fallbackNote + "下载完成，点「安装」继续。",
                                readyApk = result.apk.absolutePath,
                                readySha256 = resolvedApp.sha256,
                                readyVersion = resolvedApp.version,
                                targetVersion = resolvedApp.version,
                                targetSize = resolvedApp.size, note = fallbackNote))
                        }
                    }
                }
            } catch (e: CancellationException) {
                if (guard.isCurrent(gen))
                    setDl(key, DlState(msg = "已取消下载，已下载部分会保留续传。", cancelled = true))
                throw e
            }
            }
        }
        registerJob(key, job)
    }

    fun cancelOpenAppDownload(app: OpenApp) =
        cancelDownload(openAppKey(app), "已取消，已下载部分会保留续传。")

    fun redownloadOpenApp(app: OpenApp) {
        val key = openAppKey(app)
        if (jobOf(key)?.isActive == true) return // never delete files under a running task
        if (!canStartOpenAppDownload(app.id, busyOpenAppIds())) return // single-flight
        val guard = dlGuards.getOrPut(key) { GenerationGuard() }
        val gen = guard.next()
        setDl(key, DlState(busy = true, msg = "准备重新下载…"))
        val job = viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { // file deletion never runs on the main thread
                    File(File(ctx.cacheDir, "openapps"), app.id + ".apk").delete()
                    File(File(ctx.cacheDir, "openapps"), app.id + ".apk.tmp").delete()
                    File(File(ctx.cacheDir, "openapps"), app.id + "-chunks")
                        .listFiles()?.forEach { it.delete() }
                }
                if (!guard.isCurrent(gen)) return@launch // cancelled during delete: don't restart
                setDl(key, DlState())
                startOpenAppDownload(app)
            } catch (e: CancellationException) {
                if (guard.isCurrent(gen))
                    setDl(key, DlState(msg = "已取消重新下载。", cancelled = true))
                throw e
            }
        }
        registerJob(key, job) // registered: cancel works during the delete phase too
    }

    /**
     * Cache sweep beyond the three components (called on IO; busy/protected sets
     * are re-read fresh per delete inside): Huawei helper packages already
     * installed OK, stale self-update APKs (any version other than the
     * ready/current target, never while downloading), stale sibling files.
     */
    fun cleanupStaleCaches(okIds: Set<String>) {
        // Busy/protected sets are re-read fresh before every single delete:
        // a download that started after the caller's snapshot is never deleted
        // from under itself, sidecars included.
        cleanupInstalledCaches(ctx.cacheDir, okIds, busyIds = { busyIds() })
        val updates = File(ctx.cacheDir, "updates")
        if (updates.exists()) {
            // Snapshot with mtimes; each candidate is re-checked right
            // before deletion, so a file touched (download resumed) after
            // the listing is never deleted from under the writer.
            val candidates = updates.listFiles()
                ?.filter { it.isFile && it.name.startsWith("DustGo-") }
                ?.map { it to it.lastModified() } ?: emptyList()
            candidates.forEach { (f, mtime) ->
                if (!f.isFile || f.lastModified() != mtime) return@forEach
                // Re-check live state per file, not once for the whole sweep.
                if (updateDownloading || updateInstalling) return@forEach
                val keepVersions = setOfNotNull(
                    updateReadyVersion.takeIf { it.isNotEmpty() }, updateInfo?.version)
                val v = f.name.removePrefix("DustGo-").removeSuffix(".src")
                    .removeSuffix(".tmp").removeSuffix(".apk")
                if (v in keepVersions) return@forEach
                // A sidecar bound to a still-present tmp is never dropped alone.
                if (f.name.endsWith(".tmp.src") &&
                    File(updates, f.name.removeSuffix(".src")).exists()) return@forEach
                if (f.lastModified() != mtime) return@forEach // touched since listing: keep
                f.delete()
            }
        }
        cleanupOpenAppCacheRechecked(File(ctx.cacheDir, "openapps"))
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
     * The racers run in a detached scope: a child stuck in DNS/blocking IO must not
     * hold the 20s cap hostage the way coroutineScope (which joins children) would.
     */
    private suspend fun fetchLatest(): ReleaseInfo? {
        val t = System.currentTimeMillis()
        val tracker = ConnTracker<HttpURLConnection> { it.disconnect() }
        val results = Channel<ReleaseInfo?>(Channel.UNLIMITED)
        val urls = UPDATE_INDEX_URLS.map { "$it?t=$t" } +
            "https://api.github.com/repos/15482105zl-wq/DustGo/releases/latest"
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val racers = urls.mapIndexed { i, u ->
            scope.async {
                val info = runCatchingNC {
                    val text = fetchTextTracked(u, tracker)
                    if (i < UPDATE_INDEX_URLS.size) parseUpdateIndex(text) else parseRelease(text)
                }.getOrNull()
                results.trySend(info)
            }
        }
        val found = mutableListOf<ReleaseInfo>()
        var remaining = racers.size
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
            racers.forEach { it.cancel() }
            results.close()
            withContext(NonCancellable + Dispatchers.IO) { tracker.closeAndDisconnectAll() }
        }
        return pickLatestRelease(found)
    }

    private fun clearUpdateReady() {
        updateReadyApk = null; updateReadySha256 = ""; updateReadyVersion = ""
    }

    private fun applyLatest(info: ReleaseInfo, auto: Boolean, showDialog: Boolean = true) {
        prefs.edit().putLong("last_update_check", System.currentTimeMillis()).apply()
        if (compareVersion(info.version, BuildConfig.VERSION_NAME) > 0) {
            updateInfo = info; updateInfoAtMs = System.currentTimeMillis()
            // A ready APK for any other version is stale now; never let it cross with
            // the newer target.
            if (updateReadyVersion.isNotEmpty() && updateReadyVersion != info.version)
                clearUpdateReady()
            prefs.edit().putString("known_latest", info.version).apply()
            val dismissed = prefs.getString("dismissed_update", "") == info.version
            if (!auto) updateMsg = "有新版本 ${info.version}（当前 ${BuildConfig.VERSION_NAME}），点「立即更新」在应用内下载安装。"
            if (showDialog && shouldShowUpdateDialog(auto, dismissed, snoozedThisLaunch))
                showUpdateDialog = true
        } else {
            updateInfo = null; updateInfoAtMs = 0; showUpdateDialog = false
            clearUpdateReady()
            prefs.edit().remove("known_latest").apply()
            if (!auto) updateMsg = "已是最新版本 ${BuildConfig.VERSION_NAME}。"
        }
    }

    /**
     * Check / download / install-verify are mutually exclusive and single-flight:
     * while a check is in flight, download/install entry points refuse to start
     * (see canStartUpdatePhase), so the check result lands first and an old
     * package can never pop the installer after a newer version was found.
     * Cancelling the check instead would leave the newer version undiscovered
     * and the old package would still install — that is not a fix. checkGen
     * remains as defence against any superseded check applying late.
     */

    /** Check only — never starts a download. Always refreshes, even if a version is known. */
    fun checkUpdate(auto: Boolean = false) {
        if (updateChecking || updateDownloading || updateInstalling) return
        updateChecking = true; if (!auto) updateMsg = "正在检查更新…"
        val gen = ++checkGen
        checkJob = viewModelScope.launch {
            try {
                val info = fetchLatest()
                if (gen != checkGen) return@launch // superseded: drop the result
                updateChecking = false
                if (updateDownloading || updateInstalling) return@launch
                if (info == null) {
                    if (!auto) updateMsg = "检查更新失败，请检查网络后重试。"
                    return@launch
                }
                applyLatest(info, auto)
            } catch (e: CancellationException) {
                if (gen == checkGen) updateChecking = false; throw e
            }
        }.also { job -> job.invokeOnCompletion { if (checkJob === job) checkJob = null } }
    }

    fun dismissUpdateDialog(neverThisVersion: Boolean) {
        showUpdateDialog = false
        if (!neverThisVersion) snoozedThisLaunch = true // 稍后提示: quiet until next launch
        if (neverThisVersion) updateInfo?.let {
            prefs.edit().putString("dismissed_update", it.version).apply() }
    }

    fun startSelfUpdate() {
        val info = updateInfo ?: return
        if (!canStartUpdatePhase(updateChecking, updateDownloading, updateInstalling)) return
        val gen = updateGuard.next()
        val old = updateJob
        // Old ready must not cross with the new download: clear it before starting so
        // 继续安装 can never install the previous package mid-download.
        clearUpdateReady()
        showUpdateDialog = false; updateDownloading = true; updateFraction = 0f
        updateMsg = "正在下载新版 ${info.version}…"
        val job = viewModelScope.launch {
            val self = currentCoroutineContext()[Job]
            if (old != null && old !== self) old.cancelAndJoin()
            if (!updateGuard.isCurrent(gen)) return@launch
            updateGate.run { // one self-update writer at a time, cancel+restart safe
            try {
                // Stale updateInfo (restored from prefs, no urls, or checked long ago)
                // is refreshed first so we never download a superseded/lower package.
                var cur = info
                val stale = updateAction(cur, BuildConfig.VERSION_NAME) ==
                    UpdateAction.FETCH_THEN_DOWNLOAD ||
                    System.currentTimeMillis() - updateInfoAtMs > 3_600_000
                if (stale) {
                    updateMsg = "正在获取新版下载地址…"
                    checkJob?.cancelAndJoin()
                    val fresh = fetchLatest()
                    if (!updateGuard.isCurrent(gen)) return@run
                    if (fresh == null || fresh.apkUrls.isEmpty() ||
                        compareVersion(fresh.version, BuildConfig.VERSION_NAME) <= 0) {
                        updateDownloading = false
                        if (fresh != null) applyLatest(fresh, auto = true, showDialog = false)
                        updateMsg = if (fresh != null &&
                            compareVersion(fresh.version, BuildConfig.VERSION_NAME) <= 0)
                            "已是最新版本 ${BuildConfig.VERSION_NAME}。"
                        else "获取新版下载地址失败，请检查网络后重试。"
                        return@run
                    }
                    // Highest known version wins; a lagging mirror must not downgrade us.
                    cur = if (cur.apkUrls.isNotEmpty() &&
                        compareVersion(cur.version, fresh.version) > 0) cur else fresh
                    // Stale refresh inside a download must never re-pop a
                    // dialog the user just dismissed.
                    applyLatest(cur, auto = true, showDialog = false); showUpdateDialog = false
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
                        val arch = withContext(Dispatchers.IO) { archiveCertInfo(ctx, result.apk) }
                        val own = withContext(Dispatchers.IO) { ownCertInfo(ctx) }
                        if (!updateGuard.isCurrent(gen)) return@run
                        updateDownloading = false
                        if (arch == null || !verifySelfUpdate(arch.pkg, arch.current,
                                arch.history, own.current)) {
                            withContext(Dispatchers.IO) { result.apk.delete() }
                            updateMsg = "新版安装包包名或签名对不上，已拒绝安装，请稍后重试。"
                        } else if (updateInfo?.version != cur.version) {
                            // Target moved on while downloading: never pop the
                            // installer for a superseded package.
                            updateMsg = "已发现更新的版本，请重新点「立即更新」。"
                            updateReadyApk = null; updateReadySha256 = ""
                            updateReadyVersion = ""
                        } else if (Foreground.isForeground) {
                            val err = openInstaller(ctx, result.apk)
                            updateMsg = err ?: "已打开系统安装，装完即是新版。"
                            updateReadyApk = if (err != null) result.apk.absolutePath else null
                            updateReadySha256 = cur.apkSha256
                            updateReadyVersion = cur.version
                        } else {
                            updateMsg = "新版下载完成，点「继续安装」。"
                            updateReadyApk = result.apk.absolutePath
                            updateReadySha256 = cur.apkSha256
                            updateReadyVersion = cur.version
                        }
                    }
                }
            } catch (e: CancellationException) {
                if (updateGuard.isCurrent(gen)) {
                    updateDownloading = false; updateInstalling = false
                    updateMsg = "已取消下载新版。"
                }
                throw e
            }
            }
        }
        updateJob = job
        job.invokeOnCompletion {
            if (updateJob === job) {
                updateJob = null
                val stale = synchronized(stateLock) { dlTrackers.remove("selfupdate") }
                if (stale != null) Thread { stale.closeAndDisconnectAll() }.start()
            }
        }
    }

    fun cancelSelfUpdate() {
        if (!updateDownloading && !updateInstalling) return
        updateGuard.next() // invalidate the running task so late writes cannot revive state
        disconnectTracker("selfupdate")
        updateJob?.cancel()
        updateDownloading = false; updateInstalling = false
        updateMsg = "已取消下载新版。"
    }

    fun installUpdateReady() {
        val path = updateReadyApk ?: return
        if (!canStartUpdatePhase(updateChecking, updateDownloading, updateInstalling)) return
        // Ready package must match the current target version; anything else is stale.
        val target = updateInfo?.version
        if (target == null || updateReadyVersion != target ||
            compareVersion(updateReadyVersion, BuildConfig.VERSION_NAME) <= 0) {
            clearUpdateReady()
            updateMsg = "新版安装包已过期，请重新检查更新后下载。"
            return
        }
        val sha = updateReadySha256
        val gen = updateGuard.next()
        updateInstalling = true
        updateMsg = "正在校验新版安装包…"
        val job = viewModelScope.launch {
            try {
                val ok = withContext(Dispatchers.IO) {
                    val f = File(path)
                    if (!f.exists() || !readyHashOk(sha,
                            runCatchingNC { sha256Hex(f) }.getOrNull()))
                        false
                    else {
                        val arch = archiveCertInfo(ctx, f); val own = ownCertInfo(ctx)
                        arch != null && verifySelfUpdate(arch.pkg, arch.current,
                            arch.history, own.current)
                    }
                }
                if (!updateGuard.isCurrent(gen)) return@launch
                updateInstalling = false
                if (!ok) {
                    withContext(Dispatchers.IO) { File(path).delete() }
                    clearUpdateReady()
                    updateMsg = "新版安装包校验没通过或文件已不在了，请重新下载。"; return@launch
                }
                if (updateInfo?.version != updateReadyVersion) {
                    clearUpdateReady()
                    updateMsg = "新版安装包已过期，请重新检查更新后下载。"; return@launch
                }
                if (!canPopInstaller(Foreground.isForeground, false, false)) {
                    updateMsg = "新版下载完成，点「继续安装」。"; return@launch
                }
                val err = openInstaller(ctx, File(path))
                updateMsg = err ?: "已打开系统安装，装完即是新版。"
                if (err == null) clearUpdateReady()
            } catch (e: CancellationException) {
                if (updateGuard.isCurrent(gen)) {
                    updateInstalling = false; updateMsg = "已取消校验，可点「继续安装」重试。"
                }
                throw e
            }
        }
        updateJob = job // registered: cancelSelfUpdate can stop the verify phase too
        job.invokeOnCompletion { if (updateJob === job) updateJob = null }
    }
}
