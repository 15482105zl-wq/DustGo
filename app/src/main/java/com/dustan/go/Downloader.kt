package com.dustan.go

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.SigningInfo
import android.net.Uri
import android.os.Build
import android.os.StatFs
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

const val UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/120.0 Mobile Safari/537.36"
val CONFIG_URLS = expandJsDelivr(
    "https://cdn.jsdelivr.net/gh/15482105zl-wq/DustGo@main/config/packages.json") +
    "https://raw.githubusercontent.com/15482105zl-wq/DustGo/main/config/packages.json"

/** Self-update index on the mirror branch (dustgo-<version>.apk + legacy dustgo.apk + index.json). */
val UPDATE_INDEX_URLS = expandJsDelivr(
    "https://cdn.jsdelivr.net/gh/15482105zl-wq/DustGo@mirror/index.json") +
    "https://raw.githubusercontent.com/15482105zl-wq/DustGo/mirror/index.json"

/** Last host that actually served bytes; preferred for the next chunk/file. */
object PreferredSource { @Volatile var host: String? = null }

/** Global pool so concurrent downloads cannot together oversell free storage. */
val downloadStorage = StorageReservations()

/** Text responses (config / release JSON) are small; anything bigger is refused, never OOM. */
const val MAX_TEXT_BYTES: Long = 4L * 1024 * 1024

fun openConn(url: String, tracker: ConnTracker<HttpURLConnection>,
             accept: String? = null,
             connectMs: Int = 15_000, readMs: Int = 30_000,
             headers: Map<String, String> = emptyMap()): HttpURLConnection {
    require(url.startsWith("https://")) { "non-https url rejected" }
    // Follow redirects manually (max 5) so a redirect can never downgrade to http:
    // every hop's Location must resolve to an https target or the request is refused.
    var current = url
    repeat(6) {
        val c = (URL(current).openConnection() as HttpURLConnection).apply {
            connectTimeout = connectMs; readTimeout = readMs
            setRequestProperty("User-Agent", UA)
            if (accept != null) setRequestProperty("Accept", accept)
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
            instanceFollowRedirects = false
        }
        try {
            // Register before the blocking responseCode read, so a caller sweeping
            // disconnects can always reach this connection (no registration race).
            if (!tracker.register(c)) throw IOException("connection abandoned")
            val code = c.responseCode
            if (!isRedirectCode(code)) return c
            val next = redirectTarget(current, c.getHeaderField("Location"))
            c.disconnect(); tracker.unregister(c)
            if (next == null) throw IOException("redirect to non-https refused")
            current = next
        } catch (e: Exception) {
            // No exception path may leak a live connection.
            runCatching { c.disconnect() }; tracker.unregister(c)
            throw e
        }
    }
    throw IOException("too many redirects")
}

/** Read a text body with a hard byte cap; oversize/unbounded streams fail fast. */
fun readTextLimited(input: InputStream, maxBytes: Long = MAX_TEXT_BYTES): String {
    val out = java.io.ByteArrayOutputStream()
    val buf = ByteArray(1 shl 14)
    var total = 0L
    while (true) {
        val n = input.read(buf); if (n < 0) break
        total += n
        if (total > maxBytes) throw IOException("response too large (>${maxBytes} bytes)")
        out.write(buf, 0, n)
    }
    return out.toString(Charsets.UTF_8.name())
}

private fun readConnText(c: HttpURLConnection, maxBytes: Long): String {
    val declared = c.contentLengthLong
    if (declared > maxBytes) throw IOException("response too large ($declared bytes)")
    return c.inputStream.use { readTextLimited(it, maxBytes) }
}

/**
 * Single-address text fetch for update checks: tight timeouts, and every live connection
 * (including redirect hops) is registered with [tracker] before its blocking read, so the
 * caller can disconnect() them all — coroutine cancellation alone does not interrupt a
 * blocking socket read. A connection registered after the tracker closed is disconnected
 * on the spot and this fetch fails fast.
 */
fun fetchTextTracked(url: String, tracker: ConnTracker<HttpURLConnection>,
                     maxBytes: Long = MAX_TEXT_BYTES): String {
    val c = openConn(url, tracker, connectMs = 8_000, readMs = 8_000)
    try {
        if (c.responseCode !in 200..299) throw IOException("HTTP ${c.responseCode}")
        return readConnText(c, maxBytes)
    } finally { c.disconnect(); tracker.unregister(c) }
}

/**
 * Domestic mirror index first: all jsDelivr hosts + raw in parallel (caches
 * disagree, a stale host must not cover a newer one), short timeouts, take
 * the newest valid parse; grace window after the first valid answer, hard
 * cap overall. Null when every address fails — caller tries GitHub next.
 */
fun fetchOpenAppMirror(app: OpenApp, tracker: ConnTracker<HttpURLConnection>): OpenApp? {
    val urls = openAppMirrorIndexUrls(app)
    val pool = java.util.concurrent.Executors.newFixedThreadPool(
        minOf(urls.size, 8)) { r -> Thread(r, "dustgo-mirror").apply { isDaemon = true } }
    try {
        val futures = urls.map { u ->
            pool.submit<OpenApp?> {
                val c = openConn(u, tracker, connectMs = 5_000, readMs = 5_000)
                try {
                    if (c.responseCode !in 200..299) throw IOException("HTTP ${c.responseCode}")
                    parseOpenAppMirrorIndex(app, readConnText(c, MAX_TEXT_BYTES))
                        ?: throw IOException("invalid mirror index")
                } finally { c.disconnect(); tracker.unregister(c) }
            }
        }
        val valid = mutableListOf<OpenApp>()
        val startMs = System.currentTimeMillis()
        var firstValidMs = 0L
        while (true) {
            var pending = false
            for (f in futures) {
                if (!f.isDone) { pending = true; continue }
                if (f.isCancelled) continue
                runCatching { f.get() }.getOrNull()?.let { r ->
                    if (valid.none { it.version == r.version && it.sha256 == r.sha256 }) {
                        valid += r
                        if (firstValidMs == 0L) firstValidMs = System.currentTimeMillis()
                    }
                }
            }
            val now = System.currentTimeMillis()
            if (!pending) break
            if (valid.isNotEmpty() && now - firstValidMs >= 3_000) break
            if (now - startMs >= 12_000) break
            Thread.sleep(50)
        }
        futures.forEach { it.cancel(true) }
        return valid.maxWithOrNull { a, b -> compareVersion(a.version, b.version) }
    } finally { pool.shutdownNow() }
}

/**
 * DustOra chunked mirror: parts sequential from jsDelivr hosts, each part
 * size/hash verified when the index gave a hash (pinned fallback parts have
 * none — the whole-APK hash gates), verified parts are reused on retry,
 * assembled APK hash-verified before it replaces [dst]. Any failure returns
 * Failed and the caller falls through to the GitHub asset; cancellation
 * propagates and held parts stay for resume.
 */
suspend fun downloadOpenAppChunks(
    dst: File, app: OpenApp, tracker: ConnTracker<HttpURLConnection>,
    onProgress: suspend (Float, String) -> Unit,
): DlResult = withContext(Dispatchers.IO) {
    val chunks = app.mirrorChunks.ifEmpty { openAppPinnedChunks(app) }
    if (chunks.isEmpty() || chunks.sumOf { it.size } != app.size)
        return@withContext DlResult.Failed("镜像分块不对劲")
    val parent = dst.parentFile ?: return@withContext DlResult.Failed("下载失败")
    parent.mkdirs()
    // Already-assembled verified APK: reuse, no re-download.
    val job = currentCoroutineContext()[kotlinx.coroutines.Job]
    val checkActive: () -> Unit = {
        if (job?.isActive == false) throw CancellationException("cancelled") }
    if (dst.exists() && dst.length() == app.size &&
        sha256Hex(dst, checkActive).equals(app.sha256, true))
        return@withContext DlResult.Ready(dst)
    val dir = File(parent, app.id + "-chunks").apply { mkdirs() }
    // Parts of another version are useless; drop them (keep current parts and
    // their resume tmp/sidecar) before measuring space.
    val keepNames = chunks.flatMap { c ->
        val n = c.name.substringAfter('/'); listOf(n, n + ".tmp", n + ".tmp.src") }.toSet()
    dir.listFiles()?.forEach { f -> if (f.isFile && f.name !in keepNames) f.delete() }
    // Assembly needs a second full copy beside the parts; fail plainly up
    // front instead of after downloading every chunk.
    val freeNow = StatFs(parent.absolutePath).availableBytes
    if (freeNow < app.size) return@withContext DlResult.Failed(
        "手机存储空间不够，还差约 ${(app.size - freeNow) / (1024 * 1024) + 1} MB，请清理后再下载。")
    var doneBytes = 0L
    for ((i, chunk) in chunks.withIndex()) {
        checkActive()
        val part = File(dir, chunk.name.substringAfter('/'))
        val urls = if (chunk.ref.matches(Regex("[0-9a-f]{40}"))) openAppChunkUrls(chunk)
            else OPEN_APP_JSDELIVR_HOSTS.map {
                "https://$it/gh/15482105zl-wq/DustOra@${chunk.ref}/${chunk.name}" }
        val base = doneBytes
        val result = if (isSha256Hex(chunk.sha256))
            downloadSingle(part, urls, chunk.size, chunk.sha256,
                label = app.name, tracker = tracker, preserveOrder = true) { f, _ ->
                onProgress((base + f * chunk.size) / app.size,
                    "正在下载${app.name} ${(base + f * chunk.size) / (1024 * 1024)} / ${app.size / (1024 * 1024)} MB")
            }
        else downloadSingleNoHash(part, urls, chunk.size, app.name, tracker) { f, _ ->
            onProgress((base + f * chunk.size) / app.size,
                "正在下载${app.name} ${(base + f * chunk.size) / (1024 * 1024)} / ${app.size / (1024 * 1024)} MB")
        }
        if (result is DlResult.Failed) return@withContext result
        doneBytes += chunk.size
        onProgress(doneBytes.toFloat() / app.size,
            "正在下载${app.name} ${doneBytes / (1024 * 1024)} / ${app.size / (1024 * 1024)} MB")
    }
    checkActive()
    val free = StatFs(parent.absolutePath).availableBytes
    if (free < app.size) return@withContext DlResult.Failed(
        "手机存储空间不够，还差约 ${(app.size - free) / (1024 * 1024) + 1} MB，请清理后再下载。")
    val tmp = File(parent, dst.name + ".tmp")
    try {
        tmp.outputStream().use { out ->
            for (chunk in chunks) {
                checkActive()
                File(dir, chunk.name.substringAfter('/')).inputStream().use { it.copyTo(out) }
            }
        }
        if (tmp.length() != app.size ||
            !sha256Hex(tmp, checkActive).equals(app.sha256, true)) {
            tmp.delete(); dir.listFiles()?.forEach { it.delete() }
            return@withContext DlResult.Failed("${app.name}安装包校验没通过，已清掉坏文件，请重新下载。")
        }
        renameChecked(tmp, dst, app.size, app.sha256, checkActive)
        dir.listFiles()?.forEach { it.delete() }
        DlResult.Ready(dst)
    } catch (e: CancellationException) { throw e }
    catch (e: Exception) { tmp.delete(); DlResult.Failed("下载出错：${e.message ?: "未知错误"}，请重试。") }
}

/** Chunk without a known hash: size-capped fetch, whole-APK hash gates later. */
private suspend fun downloadSingleNoHash(
    dst: File, urls: List<String>, expectedSize: Long, label: String,
    tracker: ConnTracker<HttpURLConnection>,
    onProgress: suspend (Float, String) -> Unit,
): DlResult {
    if (dst.exists() && dst.length() == expectedSize) return DlResult.Ready(dst)
    if (dst.exists()) dst.delete()
    var lastErr = ""
    for (url in urls.filter { isAllowedDownloadUrl(it) }.distinct()) {
        currentCoroutineContext().ensureActive()
        try {
            val c = openConn(url, tracker)
            try {
                if (c.responseCode !in 200..299) throw IOException("HTTP ${c.responseCode}")
                var got = 0L
                c.inputStream.use { input -> java.io.FileOutputStream(dst).use { out ->
                    val buf = ByteArray(1 shl 16)
                    while (true) { val n = input.read(buf); if (n < 0) break
                        got += n
                        if (got > expectedSize) throw IOException("下载数据超出预期大小")
                        out.write(buf, 0, n); currentCoroutineContext().ensureActive()
                        onProgress(got.toFloat() / expectedSize, "正在下载$label")
                    }
                } }
            } finally { c.disconnect(); tracker.unregister(c) }
            if (dst.length() == expectedSize) return DlResult.Ready(dst)
            lastErr = "size mismatch"; dst.delete()
        } catch (e: CancellationException) { dst.delete(); throw e }
        catch (e: Exception) { lastErr = e.message ?: ""; dst.delete() }
    }
    return DlResult.Failed("${label}下载失败，请检查网络后重试。" +
        if (lastErr.isNotBlank()) "（$lastErr）" else "")
}

/**
 * Fetch + parse the package config from every address concurrently, with a
 * tight per-address timeout (5s connect + 5s read, vs the 30s total budget):
 * one hung address can no longer eat the whole budget while the backups wait
 * their turn, and the first valid answer no longer wins by default — a stale
 * jsDelivr cache must not cover a newer raw config. Once a valid config
 * lands we wait up to 3s more for the rest, then take the newest valid
 * result (raw wins ties); overall cap 15s. Every live connection registers
 * with the tracker before its blocking read, so a total-timeout / exit sweep
 * disconnects sockets instead of leaving wandering threads behind; threads
 * still stuck after we return can start no new hop once the caller closes
 * the tracker.
 */
fun fetchConfig(urls: List<String>, tracker: ConnTracker<HttpURLConnection>,
                maxBytes: Long = MAX_TEXT_BYTES): List<PkgEntry> {
    val ordered = orderUrls(urls, PreferredSource.host).distinct()
    if (ordered.isEmpty()) throw IOException("no url")
    val pool = java.util.concurrent.Executors.newFixedThreadPool(
        minOf(ordered.size, 8)) { r -> Thread(r, "dustgo-config").apply { isDaemon = true } }
    try {
        val futures = ordered.map { u ->
            pool.submit<Pair<String, List<PkgEntry>>> {
                val c = openConn(u, tracker, connectMs = 5_000, readMs = 5_000)
                try {
                    if (c.responseCode !in 200..299) throw IOException("HTTP ${c.responseCode}")
                    val entries = parseConfig(readConnText(c, maxBytes))
                    if (!isValidConfig(entries)) throw IOException("invalid config from $u")
                    u to entries
                } finally { c.disconnect(); tracker.unregister(c) }
            }
        }
        val valid = mutableListOf<Pair<String, List<PkgEntry>>>()
        var last: Exception? = null
        val startMs = System.currentTimeMillis()
        var firstValidMs = 0L
        while (true) {
            var pending = false
            for (f in futures) {
                if (!f.isDone) { pending = true; continue }
                if (f.isCancelled) continue
                try {
                    val r = f.get()
                    if (valid.none { it.first == r.first }) {
                        valid += r
                        if (firstValidMs == 0L) firstValidMs = System.currentTimeMillis()
                    }
                } catch (e: java.util.concurrent.ExecutionException) {
                    last = e.cause as? Exception ?: e
                } catch (e: Exception) { last = e }
            }
            val now = System.currentTimeMillis()
            if (!pending) break
            // Grace window after the first valid config for a newer one to
            // land; hard cap so a hung address never holds the list hostage.
            if (valid.isNotEmpty() && now - firstValidMs >= 3_000) break
            if (now - startMs >= 15_000) break
            Thread.sleep(50)
        }
        futures.forEach { it.cancel(true) }
        if (valid.isEmpty()) throw last ?: IOException("config fetch timed out")
        // Most authoritative source first for ties: raw over CDN caches.
        val ranked = valid.sortedByDescending { hostOf(it.first) == "raw.githubusercontent.com" }
        val picked = pickNewestConfig(ranked.map { it.second })
            ?: throw last ?: IOException("no valid config")
        PreferredSource.host = hostOf(ranked.first { it.second === picked }.first)
        return picked
    } finally { pool.shutdownNow() }
}

/**
 * Move tmp onto dst, verifying the result: length must match the tmp (and the
 * expected size when given) and, on the copy fallback, the copied bytes must
 * hash to the expected sha (or the tmp's own hash). Tmp is deleted only after
 * the destination verifies, so a failed copy never destroys the only copy.
 */
private fun fsyncFile(f: File) {
    // Best-effort durability: a crash right after rename must not resurrect
    // a zero-length / stale file that later passes a size-only glance.
    runCatching { java.io.FileOutputStream(f, true).use { it.fd.sync() } }
    runCatching {
        f.parentFile?.let { dir ->
            val fd = android.system.Os.open(dir.absolutePath,
                android.system.OsConstants.O_RDONLY, 0)
            try { android.system.Os.fsync(fd) } finally { android.system.Os.close(fd) }
        }
    }
}

private fun renameChecked(tmp: File, dst: File, expectedSize: Long = -1,
                          expectedSha256: String = "",
                          checkActive: () -> Unit = {}) {
    checkActive()
    fsyncFile(tmp)
    val tmpLen = tmp.length()
    if (tmpLen <= 0) throw IOException("rename failed: empty tmp")
    if (expectedSize > 0 && tmpLen != expectedSize) throw IOException("rename failed: size mismatch")
    if (expectedSha256.isNotBlank() &&
        !sha256Hex(tmp, checkActive).equals(expectedSha256, true))
        throw IOException("rename failed: hash mismatch")
    // POSIX rename overwrites atomically; only delete dst if rename refuses.
    if (tmp.renameTo(dst) || (dst.exists() && dst.delete() && tmp.renameTo(dst))) {
        if (!dst.exists() || dst.length() != tmpLen) throw IOException("rename failed")
        fsyncFile(dst)
        return
    }
    // Cross-filesystem fallback: copy, then re-verify length + hash before dropping tmp.
    val tmpHash = if (expectedSha256.isNotBlank()) expectedSha256 else sha256Hex(tmp, checkActive)
    tmp.inputStream().use { i -> dst.outputStream().use { o ->
        val buf = ByteArray(1 shl 16)
        while (true) { checkActive(); val n = i.read(buf); if (n < 0) break; o.write(buf, 0, n) }
    } }
    if (!dst.exists() || dst.length() != tmpLen ||
        !sha256Hex(dst, checkActive).equals(tmpHash, true)) {
        dst.delete()
        throw IOException("rename failed: copy verify failed")
    }
    fsyncFile(dst)
    tmp.delete()
}

/** Failure that retrying the same address cannot fix; message is user-facing. */
class DeterministicDlException(message: String) : IOException(message)

/** Internal signal: drop the partial and restart this address from byte zero, once. */
private class RestartDownloadException : IOException("restart full download")

/** Storage reservation could not grow back: fail the whole download, say so plainly. */
private class StorageFullException :
    IOException("手机存储空间不够，请清理后再下载。")

sealed class DlResult {
    data class Ready(val apk: File) : DlResult()
    data class Failed(val message: String) : DlResult()
}

/**
 * Chunked download with per-chunk size+hash validation, multi-source fallback,
 * resume of valid chunks only, assemble + whole-file verify. A deterministic
 * failure (403/404/oversize/hash mismatch) kills only that address: every
 * remaining address is tried before the download fails. Bad assembled result
 * clears the whole cache dir. Cancellation is honoured through validation,
 * assembly and hashing, and storage is reserved globally up front.
 */
suspend fun downloadPackage(
    cacheRoot: File, entry: PkgEntry,
    tracker: ConnTracker<HttpURLConnection>,
    onProgress: suspend (fraction: Float, message: String) -> Unit,
): DlResult = withContext(Dispatchers.IO) {
    var reservation: StorageReservations.Reservation? = null
    try {
        // Defence in depth: the full entry gate (chunk count/sizes/hashes/urls
        // included), never let an unvalidated entry drive paths or sizes.
        if (!isValidPkgEntry(entry))
            return@withContext DlResult.Failed("下载配置不对劲，已停止下载，请稍后再试。")
        val job = currentCoroutineContext()[kotlinx.coroutines.Job]
        val checkActive: () -> Unit = {
            if (job?.isActive == false) throw CancellationException("cancelled") }
        val pkgsRoot = File(cacheRoot, "pkgs").apply { mkdirs() }
        val dir = File(pkgsRoot, cacheDirName(entry))
        // Canonical containment: the cache dir must sit directly under pkgs/.
        if (dir.canonicalFile.parentFile != pkgsRoot.canonicalFile)
            return@withContext DlResult.Failed("下载配置不对劲，已停止下载，请稍后再试。")
        dir.mkdirs()
        // Clean stale dirs for the same id (old versions / legacy unversioned dir), never the current one.
        pkgsRoot.listFiles()?.filter {
            it.isDirectory && it.canonicalFile != dir.canonicalFile &&
                it.canonicalFile.parentFile == pkgsRoot.canonicalFile &&
                (it.name == entry.id || it.name.startsWith(entry.id + "-"))
        }?.forEach { checkActive(); safeDeleteRecursively(it, pkgsRoot) }

        // A finished assembled APK (or a complete assemble-tmp from a crash
        // before rename) that verifies is reused outright — never charged
        // again in the space check below.
        val apkFile = File(dir, "${entry.id}.apk")
        val apkTmpFile = File(dir, "${entry.id}.apk.tmp")
        if (apkFile.exists() && apkFile.length() == entry.size &&
            sha256Hex(apkFile, checkActive).equals(entry.sha256, true))
            return@withContext DlResult.Ready(apkFile)
        if (apkTmpFile.exists() && apkTmpFile.length() == entry.size &&
            sha256Hex(apkTmpFile, checkActive).equals(entry.sha256, true)) {
            renameChecked(apkTmpFile, apkFile, entry.size, entry.sha256, checkActive)
            return@withContext DlResult.Ready(apkFile)
        }
        // Validate held chunks first; only valid ones count toward space and progress.
        val valid = entry.chunks.mapIndexed { i, meta ->
            checkActive(); chunkValid(File(dir, "part$i"), meta, checkActive) }
        val validBytes = entry.chunks.withIndex().filter { valid[it.index] }.sumOf { it.value.size }
        // Drop every stale byte that will be truncated/deleted anyway BEFORE
        // measuring free space: a leftover assemble-tmp (up to a full APK),
        // a bad assembled APK, invalid chunks and chunk tmps were counted
        // twice — once held on disk shrinking free space, once in the need
        // below — falsely reporting 空间不够 on low-storage phones and
        // wedging the download forever. None of these are resumable.
        checkActive()
        if (apkTmpFile.exists()) apkTmpFile.delete()
        if (apkFile.exists()) apkFile.delete()
        entry.chunks.indices.forEach { i ->
            if (!valid[i]) File(dir, "part$i").delete()
            File(dir, "part$i.tmp").delete()
        }
        val free = StatFs(cacheRoot.absolutePath).availableBytes
        val short = spaceShortfall(entry, validBytes, free)
        if (short > 0) return@withContext DlResult.Failed(
            "手机存储空间不够，还差约 ${short / (1024 * 1024) + 1} MB，请清理后再下载。")
        // Reserve remaining chunk bytes + assembled APK against other downloads.
        val need = (entry.size - validBytes).coerceAtLeast(0) + entry.size
        reservation = downloadStorage.tryAcquire(need, free)
            ?: return@withContext DlResult.Failed(
                "手机存储空间不够（其他下载正在占用），请等其他下载完成或清理后再下载。")
        // Every reservation change goes through here with fresh free space:
        // shrinking is free, but growing back (bad chunk re-download after
        // the reservation shrank) must re-check the pool against current
        // space or concurrent downloads oversell it. Refusal fails the
        // whole download with a plain space message, never writes anyway.
        // No false positive: free space is queried after the bytes in
        // question landed/were deleted, so held bytes are not charged twice.
        fun updateReservation(target: Long) {
            if (reservation?.update(target) {
                    StatFs(cacheRoot.absolutePath).availableBytes } == false)
                throw StorageFullException()
        }

        var doneBytes = validBytes
        for ((i, meta) in entry.chunks.withIndex()) {
            currentCoroutineContext().ensureActive()
            val f = File(dir, "part$i")
            if (valid[i]) { onProgress(doneBytes.toFloat() / entry.size.coerceAtLeast(1),
                "第 ${i + 1}/${entry.chunks.size} 块已下载，继续…"); continue }
            if (f.exists()) f.delete() // bad/truncated chunk: re-download only this one
            val urls = orderUrls(meta.urls, PreferredSource.host).filter { isAllowedChunkUrl(it) }
            if (urls.isEmpty()) return@withContext DlResult.Failed(
                "下载配置不对劲，已停止下载，请稍后再试。")
            var ok = false; var lastErr = ""; var lastDeterministic = ""
            val deadUrls = mutableSetOf<String>()
            var retryAfterWait = 0L
            for (round in 1..3) {
                for (url in urls) {
                    if (url in deadUrls) continue
                    currentCoroutineContext().ensureActive()
                    try {
                        onProgress(doneBytes.toFloat() / entry.size.coerceAtLeast(1),
                            "正在下载第 ${i + 1}/${entry.chunks.size} 块…")
                        val tmp = File(dir, "part$i.tmp")
                        // Re-download after a bad/short chunk: the reservation
                        // shrank as those bytes landed, so grow it back to
                        // the full remaining need BEFORE writing (deleting
                        // the stale tmp first returns its bytes to free
                        // space) — never write unaccounted bytes.
                        if (tmp.exists()) tmp.delete()
                        updateReservation((entry.size - doneBytes).coerceAtLeast(0) + entry.size)
                        val c = openConn(url, tracker)
                        try {
                            val code = c.responseCode
                            if (isDeterministicHttp(code)) {
                                deadUrls += url
                                lastDeterministic = "下载失败（服务器返回 $code），请稍后再试。"
                                throw DeterministicDlException(lastDeterministic)
                            }
                            if (code !in 200..299) {
                                retryAfterMs(c.getHeaderField("Retry-After"))
                                    ?.let { retryAfterWait = maxOf(retryAfterWait, it) }
                                throw IOException("HTTP $code")
                            }
                            if (c.contentLengthLong > meta.size) {
                                tmp.delete(); deadUrls += url
                                lastDeterministic = "下载数据超出预期大小，已停止。"
                                throw DeterministicDlException(lastDeterministic)
                            }
                            var chunkGot = 0L
                            c.inputStream.use { input -> tmp.outputStream().use { out ->
                                val buf = ByteArray(1 shl 16)
                                while (true) { val n = input.read(buf); if (n < 0) break
                                    chunkGot += n
                                    if (chunkGot > meta.size) {
                                        tmp.delete(); deadUrls += url
                                        lastDeterministic = "下载数据超出预期大小，已停止。"
                                        throw DeterministicDlException(lastDeterministic)
                                    }
                                    out.write(buf, 0, n); currentCoroutineContext().ensureActive()
                                    updateReservation(
                                        (entry.size - doneBytes - chunkGot).coerceAtLeast(0) + entry.size)
                                }
                            } }
                        } finally { c.disconnect(); tracker.unregister(c) }
                        checkActive()
                        if (!chunkValid(tmp, meta, checkActive)) {
                            if (chunkFailureKind(
                                    if (tmp.exists()) tmp.length() else -1, meta.size, false)
                                == ChunkFailure.TRANSIENT) {
                                // Short/missing read is transient (same口径 as
                                // single-file): retry, do not kill the address.
                                tmp.delete()
                                throw IOException("chunk short read")
                            }
                            // Wrong bytes from this source: kill it, try the next address.
                            tmp.delete(); deadUrls += url
                            lastDeterministic = "下载校验没通过，已清掉坏文件，请重新下载。"
                            throw DeterministicDlException(lastDeterministic)
                        }
                        renameChecked(tmp, f, meta.size, meta.sha256, checkActive)
                        PreferredSource.host = hostOf(url); ok = true; break
                    } catch (e: CancellationException) { throw e }
                    catch (e: StorageFullException) { throw e }
                    catch (e: DeterministicDlException) { lastDeterministic = e.message ?: "" }
                    catch (e: Exception) { lastErr = e.message ?: "" }
                }
                if (ok || deadUrls.size >= urls.size) break
                if (round < 3) {
                    delay(maxOf(retryBackoffMs(round), retryAfterWait))
                    retryAfterWait = 0
                }
            }
            if (!ok) return@withContext DlResult.Failed(
                lastDeterministic.ifBlank {
                    "下载失败，请检查网络后重试（已下载的块会保留，不用从头来）。" } +
                    if (lastDeterministic.isBlank() && lastErr.isNotBlank()) "（$lastErr）" else "")
            doneBytes += meta.size
            updateReservation((entry.size - doneBytes).coerceAtLeast(0) + entry.size)
            onProgress(doneBytes.toFloat() / entry.size.coerceAtLeast(1),
                "已下载 ${doneBytes / (1024 * 1024)} / ${entry.size / (1024 * 1024)} MB")
        }

        // Assemble with cancellation checks throughout; reservation shrinks as bytes land.
        checkActive()
        val apkTmp = File(dir, "${entry.id}.apk.tmp"); val apk = File(dir, "${entry.id}.apk")
        var copied = 0L
        apkTmp.outputStream().use { out ->
            val buf = ByteArray(1 shl 16)
            entry.chunks.indices.forEach { i ->
                File(dir, "part$i").inputStream().use { input ->
                    while (true) { checkActive(); val n = input.read(buf); if (n < 0) break
                        out.write(buf, 0, n); copied += n
                        updateReservation((entry.size - copied).coerceAtLeast(0)) }
                }
            }
        }
        checkActive()
        if (apkTmp.length() != entry.size) {
            safeDeleteRecursively(dir, pkgsRoot)
            return@withContext DlResult.Failed("安装包大小对不上，已清掉坏文件，请重新下载。")
        }
        if (!sha256Hex(apkTmp, checkActive).equals(entry.sha256, true)) {
            safeDeleteRecursively(dir, pkgsRoot)
            return@withContext DlResult.Failed("安装包校验没通过，已清掉坏文件，请重新下载。")
        }
        checkActive()
        renameChecked(apkTmp, apk, entry.size, entry.sha256, checkActive)
        DlResult.Ready(apk)
    } catch (e: CancellationException) { throw e }
    catch (e: StorageFullException) { DlResult.Failed(e.message ?: "手机存储空间不够，请清理后再下载。") }
    catch (e: Exception) { DlResult.Failed("下载出错：${e.message ?: "未知错误"}，请重试。") }
    finally { reservation?.release() }
}

/** Resume sidecar: binds a partial tmp to the exact source + expected size/sha (+ETag). */
private data class ResumeBinding(val url: String, val size: Long, val sha256: String,
                                 val etag: String, val lastModified: String)

private fun sidecarFile(tmp: File): File = File(tmp.parentFile, tmp.name + ".src")

private fun writeBinding(tmp: File, b: ResumeBinding) {
    // Atomic sidecar: write + fsync a temp file, then rename over the old
    // binding, so a crash never leaves a half-written binding that could
    // splice a partial onto the wrong source.
    val dst = sidecarFile(tmp)
    val staging = File(dst.parentFile, dst.name + ".staging")
    try {
        java.io.FileOutputStream(staging).use { out ->
            out.write(("url=${b.url}\nsize=${b.size}\nsha=${b.sha256}\n" +
                "etag=${b.etag}\nlm=${b.lastModified}\n").toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
        if (!staging.renameTo(dst)) throw IOException("sidecar rename failed")
        fsyncFile(dst)
    } catch (e: Exception) {
        // A stale binding must never mis-bind new bytes: drop it (no resume
        // is safe, wrong resume is not).
        runCatching { staging.delete() }; runCatching { dst.delete() }
    }
}

private fun readBinding(tmp: File): ResumeBinding? = try {
    val f = sidecarFile(tmp)
    if (!f.exists() || f.length() > 8192) null
    else {
        val m = f.readLines().mapNotNull {
            val eq = it.indexOf('='); if (eq <= 0) null else it.substring(0, eq) to it.substring(eq + 1)
        }.toMap()
        val url = m["url"]?.takeIf { it.isNotBlank() } ?: return null
        ResumeBinding(url, m["size"]?.toLongOrNull() ?: -1, m["sha"] ?: "",
            m["etag"] ?: "", m["lm"] ?: "")
    }
} catch (e: Exception) { null }

private fun bindingMatches(b: ResumeBinding?, url: String, size: Long, sha256: String): Boolean =
    b != null && b.url == url && b.size == size && b.sha256.equals(sha256, true)

/**
 * Single-file download (self-update / sibling APK) with multi-source fallback.
 * A deterministic failure (403/404/oversize/hash mismatch) kills only that
 * address; every remaining address is tried before failing. Partial files are
 * bound to their source by a sidecar and are only ever resumed from that same
 * address with the same expected size/sha (and ETag when known), so bytes from
 * two sources can never be spliced. Transient failures retry with exponential
 * backoff honouring Retry-After; storage is reserved globally by remaining bytes.
 */
suspend fun downloadSingle(
    dst: File, urls: List<String>, expectedSize: Long, expectedSha256: String,
    label: String = "新版",
    tracker: ConnTracker<HttpURLConnection>,
    preserveOrder: Boolean = false,
    onProgress: suspend (Float, String) -> Unit,
): DlResult = withContext(Dispatchers.IO) {
    var reservation: StorageReservations.Reservation? = null
    try {
        // No unknown-size / hash-less downloads: every caller knows both, and
        // fetching up to the cap unverified is never acceptable.
        if (expectedSize !in 1..MAX_APK_SIZE || !isSha256Hex(expectedSha256))
            return@withContext DlResult.Failed("${label}校验信息不对劲，已停止下载，请稍后再试。")
        val parent = dst.parentFile
            ?: return@withContext DlResult.Failed("${label}下载失败，请检查网络后重试。")
        parent.mkdirs()
        // Mirror-first callers keep their order; a remembered GitHub host
        // must not jump ahead of the domestic mirror.
        val sources = (if (preserveOrder) httpsOnly(urls)
            else orderUrls(urls, PreferredSource.host))
            .filter { isAllowedDownloadUrl(it) }.distinct()
        if (sources.isEmpty())
            return@withContext DlResult.Failed("${label}下载地址不对劲，已停止下载，请稍后再试。")
        // Hashing a big cached APK must stay cancellable: check the job per buffer.
        val job = currentCoroutineContext()[kotlinx.coroutines.Job]
        val checkActive: () -> Unit = {
            if (job?.isActive == false) throw CancellationException("cancelled during verify") }
        // Finished file already on disk and verified: reuse, no re-download.
        if (dst.exists() && dst.length() > 0 &&
            (expectedSize <= 0 || dst.length() == expectedSize) &&
            (expectedSha256.isBlank() || sha256Hex(dst, checkActive).equals(expectedSha256, true)))
            return@withContext DlResult.Ready(dst)
        if (dst.exists()) dst.delete()
        val tmp = File(parent, dst.name + ".tmp")
        // A complete tmp (crash before rename) that verifies is reused, not re-downloaded.
        if (tmp.exists() && expectedSize > 0 && tmp.length() == expectedSize &&
            expectedSha256.isNotBlank() &&
            sha256Hex(tmp, checkActive).equals(expectedSha256, true)) {
            renameChecked(tmp, dst, expectedSize, expectedSha256, checkActive)
            sidecarFile(tmp).delete()
            return@withContext DlResult.Ready(dst)
        }
        // A partial tmp is resumable only when its sidecar binds it to one of the
        // current sources with this exact size/sha; anything else is dropped.
        val heldBinding = readBinding(tmp)
        val heldBytes = if (tmp.exists() && expectedSize > 0 &&
            tmp.length() in 1 until expectedSize &&
            sources.any { bindingMatches(heldBinding, it, expectedSize, expectedSha256) })
            tmp.length() else 0L
        if (tmp.exists() && heldBytes == 0L) { tmp.delete(); sidecarFile(tmp).delete() }
        // Space by remaining bytes only (held partial already sits on disk).
        val free = StatFs(parent.absolutePath).availableBytes
        val remaining = if (expectedSize > 0) (expectedSize - heldBytes).coerceAtLeast(0) else 0L
        if (expectedSize > 0 && free < remaining) return@withContext DlResult.Failed(
            "手机存储空间不够，还差约 ${(remaining - free) / (1024 * 1024) + 1} MB，请清理后再下载。")
        // Cap is the full file: a 416 / range-mismatch / hash-mismatch restart
        // deletes the held partial and re-downloads from zero, so the
        // reservation must be able to grow back to expectedSize (re-checked
        // against fresh free space at that point), not stay capped at the
        // initial remainder and under-count the rewrite.
        reservation = downloadStorage.tryAcquire(remaining, free, cap = expectedSize)
            ?: return@withContext DlResult.Failed(
                "手机存储空间不够（其他下载正在占用），请等其他下载完成或清理后再下载。")

        var lastErr = ""; var lastDeterministic = ""
        val deadUrls = mutableSetOf<String>()
        val triedUrls = mutableSetOf<String>()
        val transientFails = mutableMapOf<String, Int>()
        val restartedUrls = mutableSetOf<String>()
        var retryAfterWait = 0L
        // Round cap scales with source count: bound-partial resumes break to the
        // next round, so a fixed cap starved tail sources (see maxDownloadRounds).
        // The loop only ends early once every source is dead — never with an
        // untried source left.
        val maxRounds = maxDownloadRounds(sources.size)
        // Progress earns extra rounds (bounded): a source that keeps giving
        // clean-EOF segments is making headway and must not be judged dead
        // after two drops, nor fail a single-address download mid-resume.
        var roundLimit = maxRounds
        var round = 0
        while (round < roundLimit) {
            round++
            for (url in sources) {
                if (url in deadUrls) continue
                triedUrls += url
                currentCoroutineContext().ensureActive()
                var restartFull = false
                var resumeSameSourceNextRound = false
                val attemptStartBytes = if (tmp.exists()) tmp.length() else 0L
                do {
                    restartFull = false
                    try {
                        // Resume only a partial bound to this exact source.
                        val binding = readBinding(tmp)
                        var resumeFrom = if (tmp.exists() && expectedSize > 0 &&
                            tmp.length() in 1 until expectedSize &&
                            bindingMatches(binding, url, expectedSize, expectedSha256))
                            tmp.length() else 0L
                        if (tmp.exists() && resumeFrom == 0L) { tmp.delete(); sidecarFile(tmp).delete() }
                        val headers = mutableMapOf<String, String>()
                        if (resumeFrom > 0) {
                            headers["Range"] = "bytes=$resumeFrom-"
                            val validator = binding?.etag?.takeIf { it.isNotBlank() }
                                ?: binding?.lastModified?.takeIf { it.isNotBlank() }
                            if (validator != null) headers["If-Range"] = validator
                        }
                        val c = openConn(url, tracker,
                            if (url.contains("api.github.com")) "application/octet-stream" else null,
                            headers = headers)
                        try {
                            val code = c.responseCode
                            if (code == 416) { // resume offset beyond server file: restart full once
                                tmp.delete(); sidecarFile(tmp).delete()
                                if (url in restartedUrls) {
                                    deadUrls += url
                                    lastDeterministic = "${label}下载失败（服务器返回 416），请稍后再试。"
                                    throw DeterministicDlException(lastDeterministic)
                                }
                                restartedUrls += url; throw RestartDownloadException()
                            }
                            if (isDeterministicHttp(code)) {
                                deadUrls += url
                                lastDeterministic = "${label}下载失败（服务器返回 $code），请稍后再试。"
                                throw DeterministicDlException(lastDeterministic)
                            }
                            if (code !in 200..299) {
                                retryAfterMs(c.getHeaderField("Retry-After"))
                                    ?.let { retryAfterWait = maxOf(retryAfterWait, it) }
                                throw IOException("HTTP $code")
                            }
                            if (resumeFrom > 0 && code == 206 &&
                                !contentRangeOk(c.getHeaderField("Content-Range"), resumeFrom, expectedSize)) {
                                tmp.delete(); sidecarFile(tmp).delete()
                                if (url in restartedUrls) throw IOException("续传范围对不上")
                                restartedUrls += url; throw RestartDownloadException()
                            }
                            // ETag changed under a resume: the held prefix is another file.
                            val etag = c.getHeaderField("ETag") ?: ""
                            if (resumeFrom > 0 && code == 206 && etag.isNotBlank() &&
                                binding != null && binding.etag.isNotBlank() && etag != binding.etag) {
                                tmp.delete(); sidecarFile(tmp).delete()
                                if (url in restartedUrls) throw IOException("续传文件已变化")
                                restartedUrls += url; throw RestartDownloadException()
                            }
                            val append = resumeFrom > 0 && code == 206
                            if (!append) {
                                resumeFrom = 0
                                // Full (re)write: drop any held partial first so
                                // its bytes return to free space, then grow the
                                // reservation to the whole file BEFORE writing —
                                // a restart must never write unaccounted bytes
                                // another download already reserved against.
                                if (tmp.exists()) tmp.delete()
                                if (reservation?.update(expectedSize) {
                                        StatFs(parent.absolutePath).availableBytes } == false)
                                    throw DeterministicDlException(
                                        "手机存储空间不够，请清理后再下载。")
                            }
                            // Bind the partial to this source before bytes land.
                            writeBinding(tmp, ResumeBinding(url, expectedSize, expectedSha256,
                                etag, c.getHeaderField("Last-Modified") ?: ""))
                            var got = resumeFrom
                            val cap = if (expectedSize > 0) expectedSize else MAX_APK_SIZE
                            c.inputStream.use { input -> java.io.FileOutputStream(tmp, append).use { out ->
                                val buf = ByteArray(1 shl 16)
                                while (true) { val n = input.read(buf); if (n < 0) break
                                    got += n
                                    if (got > cap) { tmp.delete(); sidecarFile(tmp).delete()
                                        deadUrls += url
                                        lastDeterministic = "下载数据超出预期大小，已停止。"
                                        throw DeterministicDlException(lastDeterministic) }
                                    out.write(buf, 0, n); currentCoroutineContext().ensureActive()
                                    if (expectedSize > 0) {
                                        if (reservation?.update(
                                                (expectedSize - got).coerceAtLeast(0)) {
                                                StatFs(parent.absolutePath).availableBytes
                                            } == false)
                                            throw DeterministicDlException(
                                                "手机存储空间不够，请清理后再下载。")
                                        onProgress(got.toFloat() / expectedSize,
                                            "正在下载$label ${got / (1024 * 1024)} / ${expectedSize / (1024 * 1024)} MB")
                                    } else onProgress(0f, "正在下载$label ${got / (1024 * 1024)} MB") }
                            } }
                        } finally { c.disconnect(); tracker.unregister(c) }
                        checkActive()
                        if (tmp.length() == 0L || (expectedSize > 0 && tmp.length() != expectedSize)) {
                            if (expectedSize > 0 && tmp.length() > expectedSize) {
                                tmp.delete(); sidecarFile(tmp).delete(); deadUrls += url
                                lastDeterministic = "下载数据超出预期大小，已停止。"
                                throw DeterministicDlException(lastDeterministic)
                            }
                            throw IOException("size mismatch") // short read: keep bound partial, resume
                        }
                        if (expectedSha256.isNotBlank() &&
                            !sha256Hex(tmp, checkActive).equals(expectedSha256, true)) {
                            // Wrong bytes from this source: kill it, try the next address fresh.
                            tmp.delete(); sidecarFile(tmp).delete(); deadUrls += url
                            lastDeterministic = "${label}安装包校验没通过，已清掉坏文件，请重新下载。"
                            throw DeterministicDlException(lastDeterministic)
                        }
                        renameChecked(tmp, dst, expectedSize, expectedSha256, checkActive)
                        sidecarFile(tmp).delete()
                        PreferredSource.host = hostOf(url)
                        return@withContext DlResult.Ready(dst)
                    } catch (e: CancellationException) { throw e }
                    catch (e: RestartDownloadException) { restartFull = true }
                    catch (e: DeterministicDlException) { lastDeterministic = e.message ?: "" }
                    catch (e: Exception) {
                        lastErr = e.message ?: ""
                        val madeProgress = tmp.exists() && tmp.length() > attemptStartBytes
                        if (madeProgress) {
                            transientFails.remove(url)
                            if (roundLimit < maxRounds + 16) roundLimit++
                        }
                        // A bound partial is worth resuming from the same source next
                        // round instead of being thrown away for another address;
                        // after two transient failures on it, sideline it and move on.
                        val boundPartial = tmp.exists() && expectedSize > 0 &&
                            tmp.length() in 1 until expectedSize &&
                            bindingMatches(readBinding(tmp), url, expectedSize, expectedSha256)
                        if (boundPartial) {
                            val fails = (transientFails[url] ?: 0) + 1
                            transientFails[url] = fails
                            val othersLive = sources.any { it != url && it !in deadUrls }
                            // Never break to the next round while a live tail
                            // source is still untried on the last round.
                            val untriedLive = sources.any {
                                it !in deadUrls && it !in triedUrls }
                            if ((fails < 2 || !othersLive) &&
                                !(round >= roundLimit && untriedLive))
                                resumeSameSourceNextRound = true
                            else if (fails >= 2 && othersLive) deadUrls += url
                        }
                    }
                } while (restartFull)
                if (resumeSameSourceNextRound) break // next round, resume same source
            }
            if (deadUrls.size >= sources.size) break
            if (round < roundLimit) {
                delay(maxOf(retryBackoffMs(round), retryAfterWait))
                retryAfterWait = 0
            }
        }
        DlResult.Failed(lastDeterministic.ifBlank { "${label}下载失败，请检查网络后重试。" } +
            if (lastDeterministic.isBlank() && lastErr.isNotBlank()) "（$lastErr）" else "")
    } catch (e: CancellationException) { throw e }
    catch (e: Exception) { DlResult.Failed("下载出错：${e.message ?: "未知错误"}，请重试。") }
    finally { reservation?.release() }
}

data class CertInfo(val pkg: String?, val current: List<String>, val history: List<String>)

private fun certDigest(cert: android.content.pm.Signature): String =
    MessageDigest.getInstance("SHA-256").digest(cert.toByteArray())
        .joinToString("") { b -> "%02x".format(b) }

/** Current signers only: pinned gates judge who signed this APK now. */
fun currentCertHashes(info: SigningInfo?): List<String> =
    info?.apkContentsSigners?.map { certDigest(it) } ?: emptyList()

/** Verified lineage for a single signer (rotation proof); empty for multi-signer. */
private fun historyCertHashes(info: SigningInfo?): List<String> =
    if (info != null && !info.hasMultipleSigners())
        info.signingCertificateHistory?.map { certDigest(it) } ?: emptyList()
    else emptyList()

/** Archive package name + current signer certs, or null when unreadable. */
fun archiveInfo(ctx: Context, apk: File): Pair<String?, List<String>>? =
    archiveCertInfo(ctx, apk)?.let { it.pkg to it.current }

/** Archive package + current/history certs for the self-update rotation gate. */
fun archiveCertInfo(ctx: Context, apk: File): CertInfo? = try {
    val flags = PackageManager.GET_SIGNING_CERTIFICATES
    val info = ctx.packageManager.getPackageArchiveInfo(apk.absolutePath, flags) ?: return null
    CertInfo(info.packageName, currentCertHashes(info.signingInfo),
        historyCertHashes(info.signingInfo))
} catch (e: Exception) { null }

fun installedCertInfo(ctx: Context, pkg: String): CertInfo = try {
    val info = ctx.packageManager.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
    CertInfo(info.packageName, currentCertHashes(info.signingInfo),
        historyCertHashes(info.signingInfo))
} catch (e: Exception) { CertInfo(null, emptyList(), emptyList()) }

fun ownCertInfo(ctx: Context): CertInfo = installedCertInfo(ctx, ctx.packageName)

/** Open system installer; returns error message or null on success. Guides unknown-source permission first. */
fun openInstaller(ctx: Context, apk: File): String? {
    return try {
        if (Build.VERSION.SDK_INT >= 26 && !ctx.packageManager.canRequestPackageInstalls()) {
            ctx.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${ctx.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return "先允许 DustGo 安装未知应用，再点一次安装。"
        }
        val uri = FileProvider.getUriForFile(ctx, "com.dustan.go.files", apk)
        ctx.startActivity(Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
        null
    } catch (e: Exception) { "打开安装失败：${e.message ?: "未知错误"}。如提示签名冲突或版本过低，请先卸载旧版再装。" }
}

fun openUrl(ctx: Context, url: String): String? = try {
    ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); null
} catch (e: Exception) { "打开链接失败，手机上可能没有可用的浏览器。" }

/**
 * Delete cache dirs of components already installed OK, plus any pkgs dir
 * untouched for 7 days (expired partials, incl. Huawei entries), never dirs
 * being installed. The busy set is re-read fresh ([busyIds] supplier) right
 * before each delete — a download that started after the listing snapshot
 * must never have its dir deleted from under it — and each candidate's mtime
 * is re-checked too, so a dir touched after the listing survives.
 */
/**
 * Recursive delete that never follows symlinks and never leaves [root]:
 * a symlink (to a dir or file) is unlinked itself, its target untouched;
 * any child whose canonical path escapes the root is skipped (link removed).
 * [abortCheck] is re-read before every delete so a download that started
 * mid-sweep stops the sweep instead of losing files (TOCTOU narrowing).
 */
fun safeDeleteRecursively(file: File, root: File, abortCheck: () -> Boolean = { false }) {
    if (abortCheck()) return
    val rootPath = runCatching { root.canonicalFile.path }.getOrNull() ?: return
    fun inside(f: File): Boolean {
        val p = runCatching { f.canonicalFile.path }.getOrNull() ?: return false
        return p == rootPath || p.startsWith(rootPath + File.separator)
    }
    fun delete(f: File) {
        if (abortCheck()) return
        if (java.nio.file.Files.isSymbolicLink(f.toPath())) { f.delete(); return }
        if (!inside(f)) return
        if (f.isDirectory) {
            f.listFiles()?.forEach { delete(it) }
            if (!abortCheck()) f.delete()
        } else f.delete()
    }
    // The top entry itself must sit inside root (or be a symlink under it).
    val parentPath = runCatching { file.absoluteFile.parentFile?.canonicalFile?.path }.getOrNull()
    if (parentPath != rootPath && !inside(file)) return
    delete(file)
}

fun cleanupInstalledCaches(cacheRoot: File, okIds: Set<String>,
                           busyIds: () -> Set<String>,
                           nowMs: Long = System.currentTimeMillis()) {
    val pkgsRoot = File(cacheRoot, "pkgs"); if (!pkgsRoot.exists()) return
    val rootCanonical = pkgsRoot.canonicalFile
    val staleMs = 7L * 24 * 3600 * 1000
    fun matches(d: File, ids: Set<String>) =
        ids.any { id -> d.name == id || d.name.startsWith("$id-") }
    val candidates = pkgsRoot.listFiles()?.filter { d ->
        d.isDirectory && d.canonicalFile.parentFile == rootCanonical &&
            (matches(d, okIds) || nowMs - d.lastModified() > staleMs) &&
            !matches(d, busyIds())
    }?.map { it to it.lastModified() } ?: return
    candidates.forEach { (d, mtime) ->
        // Fresh busy set per candidate, immediately before deleting, and
        // re-checked during the recursive delete itself.
        if (d.exists() && d.isDirectory && d.lastModified() == mtime &&
            (matches(d, okIds) || nowMs - d.lastModified() > staleMs) &&
            !matches(d, busyIds()))
            safeDeleteRecursively(d, pkgsRoot) { matches(d, busyIds()) }
    }
}

/**
 * Sibling-app cache cleanup must never delete a file another app is using: a tmp being
 * written, an APK being verified, or a finished APK waiting to install. [keep] (and its
 * tmp/sidecar) is always kept, as is anything in the protected set — which is re-read
 * fresh ([protectedNames] supplier) right before each delete, so a download that
 * started after the listing snapshot is protected too. A resume sidecar (.tmp.src) is
 * never deleted while its tmp still exists fresh or protected: dropping the binding
 * would silently kill resumability of a live partial. Only expired files (untouched
 * for 7 days) outside that set are dropped, and each candidate's mtime is re-checked
 * right before deletion so a file touched after the listing survives.
 */
fun cleanupOpenAppCache(dir: File, keep: File?,
                        protectedNames: () -> Set<String> = { emptySet() },
                        nowMs: Long = System.currentTimeMillis()) {
    if (!dir.exists()) return
    val staleMs = 7L * 24 * 3600 * 1000
    val keepNames = if (keep == null) emptySet()
        else setOf(keep.name, keep.name + ".tmp", keep.name + ".tmp.src")
    val keepCanonical = keep?.let { runCatching { it.canonicalFile }.getOrNull() }
    fun sidecarBound(f: File, protected: Set<String>): Boolean {
        if (!f.name.endsWith(".tmp.src")) return false
        val tmp = File(dir, f.name.removeSuffix(".src"))
        return tmp.exists() && (tmp.name in protected || tmp.name in keepNames ||
            nowMs - tmp.lastModified() <= staleMs)
    }
    fun linkMtime(f: File): Long = runCatching {
        java.nio.file.Files.getLastModifiedTime(f.toPath(),
            java.nio.file.LinkOption.NOFOLLOW_LINKS).toMillis()
    }.getOrDefault(f.lastModified())
    fun deletable(f: File, protected: Set<String>): Boolean =
        // A symlink is judged by its own mtime and unlinked itself (delete()
        // never touches the target); canonical keep check applies to real files.
        (f.isFile || java.nio.file.Files.isSymbolicLink(f.toPath())) &&
            f.name !in protected && f.name !in keepNames &&
            !sidecarBound(f, protected) &&
            (java.nio.file.Files.isSymbolicLink(f.toPath()) || keepCanonical == null ||
                runCatching { f.canonicalFile }.getOrNull() != keepCanonical) &&
            nowMs - linkMtime(f) > staleMs
    val candidates = dir.listFiles()?.filter { deletable(it, protectedNames()) }
        ?.map { it to linkMtime(it) } ?: return
    candidates.forEach { (f, mtime) ->
        // Fresh protected set per candidate, immediately before deleting.
        if ((f.exists() || java.nio.file.Files.isSymbolicLink(f.toPath())) &&
            linkMtime(f) == mtime && deletable(f, protectedNames()))
            f.delete()
    }
}
