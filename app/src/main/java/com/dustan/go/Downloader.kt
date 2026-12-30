package com.dustan.go

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.StatFs
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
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

fun openConn(url: String, accept: String? = null,
             connectMs: Int = 15_000, readMs: Int = 30_000,
             onConn: ((HttpURLConnection) -> Boolean)? = null,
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
        // Register before the blocking responseCode read, so a caller sweeping
        // disconnects can always reach this connection (no registration race).
        if (onConn != null && !onConn(c)) throw IOException("connection abandoned")
        val code = c.responseCode
        if (!isRedirectCode(code)) return c
        val next = redirectTarget(current, c.getHeaderField("Location"))
        c.disconnect()
        if (next == null) throw IOException("redirect to non-https refused")
        current = next
    }
    throw IOException("too many redirects")
}

fun fetchText(urls: List<String>): String {
    var last: Exception? = null
    for (u in orderUrls(urls, PreferredSource.host)) try {
        val c = openConn(u)
        try {
            if (c.responseCode !in 200..299) throw IOException("HTTP ${c.responseCode}")
            val text = c.inputStream.bufferedReader().use { it.readText() }
            PreferredSource.host = hostOf(u)
            return text
        } finally { c.disconnect() }
    } catch (e: Exception) { last = e }
    throw last ?: IOException("no url")
}

/**
 * Single-address text fetch for update checks: tight timeouts, and every live connection
 * (including redirect hops) is registered with [tracker] before its blocking read, so the
 * caller can disconnect() them all — coroutine cancellation alone does not interrupt a
 * blocking socket read. A connection registered after the tracker closed is disconnected
 * on the spot and this fetch fails fast.
 */
fun fetchTextTracked(url: String, tracker: ConnTracker<HttpURLConnection>): String {
    val c = openConn(url, connectMs = 8_000, readMs = 8_000, onConn = tracker::register)
    try {
        if (c.responseCode !in 200..299) throw IOException("HTTP ${c.responseCode}")
        return c.inputStream.bufferedReader().use { it.readText() }
    } finally { c.disconnect() }
}

/**
 * Fetch + parse the package config, trying each address in turn. A 200 with
 * garbage/invalid content falls through to the next address instead of sticking.
 */
fun fetchConfig(urls: List<String>): List<PkgEntry> {
    var last: Exception? = null
    for (u in orderUrls(urls, PreferredSource.host)) try {
        val c = openConn(u)
        try {
            if (c.responseCode !in 200..299) throw IOException("HTTP ${c.responseCode}")
            val entries = parseConfig(c.inputStream.bufferedReader().use { it.readText() })
            if (!isValidConfig(entries)) throw IOException("invalid config from $u")
            PreferredSource.host = hostOf(u)
            return entries
        } finally { c.disconnect() }
    } catch (e: Exception) { last = e }
    throw last ?: IOException("no url")
}

private fun renameChecked(tmp: File, dst: File) {
    if (dst.exists()) dst.delete()
    if (!tmp.renameTo(dst)) { // cross-filesystem fallback
        tmp.inputStream().use { i -> dst.outputStream().use { o -> i.copyTo(o) } }
        tmp.delete()
        if (!dst.exists() || dst.length() == 0L) throw IOException("rename failed")
    }
}

/** Failure that retrying cannot fix; message is user-facing. */
class DeterministicDlException(message: String) : IOException(message)

sealed class DlResult {
    data class Ready(val apk: File) : DlResult()
    data class Failed(val message: String) : DlResult()
}

/**
 * Chunked download with per-chunk size+hash validation, dual-URL fallback, resume of valid
 * chunks only, assemble + whole-file verify. Bad assembled result clears the whole cache dir.
 */
suspend fun downloadPackage(
    cacheRoot: File, entry: PkgEntry,
    tracker: ConnTracker<HttpURLConnection>? = null,
    onProgress: suspend (fraction: Float, message: String) -> Unit,
): DlResult = withContext(Dispatchers.IO) {
    try {
        val pkgsRoot = File(cacheRoot, "pkgs").apply { mkdirs() }
        val dir = File(pkgsRoot, cacheDirName(entry)).apply { mkdirs() }
        // Clean stale dirs for the same id (old versions / legacy unversioned dir), never the current one.
        pkgsRoot.listFiles()?.filter {
            it.isDirectory && it != dir && (it.name == entry.id || it.name.startsWith(entry.id + "-"))
        }?.forEach { it.deleteRecursively() }

        // Validate held chunks first; only valid ones count toward space and progress.
        val valid = entry.chunks.mapIndexed { i, meta -> chunkValid(File(dir, "part$i"), meta) }
        val validBytes = entry.chunks.withIndex().filter { valid[it.index] }.sumOf { it.value.size }
        val free = StatFs(cacheRoot.absolutePath).availableBytes
        val short = spaceShortfall(entry, validBytes, free)
        if (short > 0) return@withContext DlResult.Failed(
            "手机存储空间不够，还差约 ${short / (1024 * 1024) + 1} MB，请清理后再下载。")

        var doneBytes = validBytes
        for ((i, meta) in entry.chunks.withIndex()) {
            currentCoroutineContext().ensureActive()
            val f = File(dir, "part$i")
            if (valid[i]) { onProgress(doneBytes.toFloat() / entry.size.coerceAtLeast(1),
                "第 ${i + 1}/${entry.chunks.size} 块已下载，继续…"); continue }
            if (f.exists()) f.delete() // bad/truncated chunk: re-download only this one
            var ok = false; var lastErr = ""
            for (attempt in 1..3) {
                for (url in orderUrls(meta.urls, PreferredSource.host)) {
                    currentCoroutineContext().ensureActive()
                    try {
                        onProgress(doneBytes.toFloat() / entry.size.coerceAtLeast(1),
                            "正在下载第 ${i + 1}/${entry.chunks.size} 块…")
                        val tmp = File(dir, "part$i.tmp")
                        val c = openConn(url, onConn = tracker?.let { t -> { conn: HttpURLConnection -> t.register(conn) } })
                        try {
                            if (c.responseCode !in 200..299) throw IOException("HTTP ${c.responseCode}")
                            var chunkGot = 0L
                            c.inputStream.use { input -> tmp.outputStream().use { out ->
                                val buf = ByteArray(1 shl 16)
                                while (true) { val n = input.read(buf); if (n < 0) break
                                    chunkGot += n
                                    if (meta.size > 0 && chunkGot > meta.size)
                                        throw DeterministicDlException("下载数据超出预期大小，已停止。")
                                    out.write(buf, 0, n); currentCoroutineContext().ensureActive() }
                            } }
                        } finally { c.disconnect() }
                        if (!chunkValid(tmp, meta)) { tmp.delete(); throw IOException("chunk verify failed") }
                        renameChecked(tmp, f); PreferredSource.host = hostOf(url); ok = true; break
                    } catch (e: CancellationException) { throw e }
                    catch (e: DeterministicDlException) { return@withContext DlResult.Failed(e.message!!) }
                    catch (e: Exception) { lastErr = e.message ?: "" }
                }
                if (ok) break
            }
            if (!ok) return@withContext DlResult.Failed(
                "下载失败，请检查网络后重试（已下载的块会保留，不用从头来）。")
            doneBytes += meta.size
            onProgress(doneBytes.toFloat() / entry.size.coerceAtLeast(1),
                "已下载 ${doneBytes / (1024 * 1024)} / ${entry.size / (1024 * 1024)} MB")
        }

        val apkTmp = File(dir, "${entry.id}.apk.tmp"); val apk = File(dir, "${entry.id}.apk")
        apkTmp.outputStream().use { out -> entry.chunks.indices.forEach { i ->
            File(dir, "part$i").inputStream().use { it.copyTo(out) } } }
        if (entry.size > 0 && apkTmp.length() != entry.size) {
            dir.deleteRecursively()
            return@withContext DlResult.Failed("安装包大小对不上，已清掉坏文件，请重新下载。")
        }
        if (entry.sha256.isNotEmpty() && !sha256Hex(apkTmp).equals(entry.sha256, true)) {
            dir.deleteRecursively()
            return@withContext DlResult.Failed("安装包校验没通过，已清掉坏文件，请重新下载。")
        }
        renameChecked(apkTmp, apk)
        DlResult.Ready(apk)
    } catch (e: CancellationException) { throw e }
    catch (e: Exception) { DlResult.Failed("下载出错：${e.message ?: "未知错误"}，请重试。") }
}

/** Single-file download (self-update APK) with dual-URL fallback and progress. */
suspend fun downloadSingle(
    dst: File, urls: List<String>, expectedSize: Long, expectedSha256: String = "",
    label: String = "新版",
    tracker: ConnTracker<HttpURLConnection>? = null,
    onProgress: suspend (Float, String) -> Unit,
): DlResult = withContext(Dispatchers.IO) {
    try {
        dst.parentFile?.mkdirs()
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
        // A complete tmp (crash before rename) that verifies is reused, not re-downloaded.
        val heldTmp = File(dst.parentFile, dst.name + ".tmp")
        if (heldTmp.exists() && expectedSize > 0 && heldTmp.length() == expectedSize &&
            expectedSha256.isNotBlank() &&
            sha256Hex(heldTmp, checkActive).equals(expectedSha256, true)) {
            renameChecked(heldTmp, dst); return@withContext DlResult.Ready(dst)
        }
        val free = StatFs(dst.parentFile!!.absolutePath).availableBytes
        if (expectedSize > 0 && free < expectedSize * 2) return@withContext DlResult.Failed(
            "手机存储空间不够，还差约 ${(expectedSize * 2 - free) / (1024 * 1024) + 1} MB，请清理后再下载。")
        var lastErr = ""
        for (attempt in 1..4) for (url in orderUrls(urls, PreferredSource.host)) {
            currentCoroutineContext().ensureActive()
            try {
                val tmp = File(dst.parentFile, dst.name + ".tmp")
                // Resume a partial tmp via Range when its size is sane; server may ignore it (200).
                var resumeFrom = if (tmp.exists() && expectedSize > 0 && tmp.length() in 1 until expectedSize)
                    tmp.length() else 0L
                if (tmp.exists() && resumeFrom == 0L) tmp.delete()
                val resumed = resumeFrom > 0
                val headers = if (resumeFrom > 0) mapOf("Range" to "bytes=$resumeFrom-") else emptyMap()
                val c = openConn(url, if (url.contains("api.github.com")) "application/octet-stream" else null,
                    onConn = tracker?.let { t -> { conn: HttpURLConnection -> t.register(conn) } },
                    headers = headers)
                try {
                    val code = c.responseCode
                    if (code == 416) { // resume offset beyond server file: drop partial, restart full
                        tmp.delete(); throw IOException("续传位置无效，重新全量下载") }
                    if (isDeterministicHttp(code))
                        throw DeterministicDlException("${label}下载失败（服务器返回 $code），请稍后再试。")
                    if (code !in 200..299) throw IOException("HTTP $code")
                    if (resumeFrom > 0 && code == 206 &&
                        !contentRangeOk(c.getHeaderField("Content-Range"), resumeFrom, expectedSize)) {
                        tmp.delete(); throw IOException("续传范围对不上，重新全量下载") }
                    val append = resumeFrom > 0 && code == 206
                    if (!append) resumeFrom = 0
                    var got = resumeFrom
                    val cap = if (expectedSize > 0) expectedSize else 512L * 1024 * 1024
                    c.inputStream.use { input -> java.io.FileOutputStream(tmp, append).use { out ->
                        val buf = ByteArray(1 shl 16)
                        while (true) { val n = input.read(buf); if (n < 0) break
                            got += n
                            if (got > cap) { tmp.delete()
                                throw DeterministicDlException("下载数据超出预期大小，已停止。") }
                            out.write(buf, 0, n); currentCoroutineContext().ensureActive()
                            if (expectedSize > 0) onProgress(got.toFloat() / expectedSize,
                                "正在下载$label ${got / (1024 * 1024)} / ${expectedSize / (1024 * 1024)} MB")
                            else onProgress(0f, "正在下载$label ${got / (1024 * 1024)} MB") }
                    } }
                } finally { c.disconnect() }
                if (tmp.length() == 0L || (expectedSize > 0 && tmp.length() != expectedSize)) {
                    if (expectedSize > 0 && tmp.length() > expectedSize) tmp.delete()
                    throw IOException("size mismatch") }
                if (expectedSha256.isNotBlank() &&
                    !sha256Hex(tmp, checkActive).equals(expectedSha256, true)) {
                    tmp.delete()
                    // A resumed file failing hash usually means the kept prefix was corrupt:
                    // retry once in full instead of failing deterministically.
                    if (resumed) throw IOException("续传文件校验没通过，重新全量下载")
                    throw DeterministicDlException("${label}安装包校验没通过，已清掉坏文件，请重新下载。") }
                renameChecked(tmp, dst); PreferredSource.host = hostOf(url)
                return@withContext DlResult.Ready(dst)
            } catch (e: CancellationException) { throw e }
            catch (e: DeterministicDlException) { return@withContext DlResult.Failed(e.message!!) }
            catch (e: Exception) { lastErr = e.message ?: "" }
        }
        DlResult.Failed("${label}下载失败，请检查网络后重试。" +
            if (lastErr.isNotBlank()) "（$lastErr）" else "")
    } catch (e: CancellationException) { throw e }
    catch (e: Exception) { DlResult.Failed("下载出错：${e.message ?: "未知错误"}，请重试。") }
}

/** Archive package name + current signer cert SHA-256 list, or null when unreadable. */
fun archiveInfo(ctx: Context, apk: File): Pair<String?, List<String>>? = try {
    val flags = PackageManager.GET_SIGNING_CERTIFICATES
    val info = ctx.packageManager.getPackageArchiveInfo(apk.absolutePath, flags) ?: return null
    val certs = info.signingInfo?.apkContentsSigners?.map {
        MessageDigest.getInstance("SHA-256").digest(it.toByteArray())
            .joinToString("") { b -> "%02x".format(b) }
    } ?: emptyList()
    info.packageName to certs
} catch (e: Exception) { null }

fun ownCerts(ctx: Context): List<String> = try {
    val info = ctx.packageManager.getPackageInfo(ctx.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
    info.signingInfo?.apkContentsSigners?.map {
        MessageDigest.getInstance("SHA-256").digest(it.toByteArray())
            .joinToString("") { b -> "%02x".format(b) }
    } ?: emptyList()
} catch (e: Exception) { emptyList() }

/** Open system installer; returns error message or null on success. Guides unknown-source permission first. */
fun openInstaller(ctx: Context, apk: File): String? {
    return try {
        if (Build.VERSION.SDK_INT >= 26 && !ctx.packageManager.canRequestPackageInstalls()) {
            ctx.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${ctx.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return "请先允许 DustGo 安装应用，打开开关后回来点「继续安装」。"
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

/** Delete cache dirs of components already installed OK (used chunks/APK), never dirs being installed. */
fun cleanupInstalledCaches(cacheRoot: File, okIds: Set<String>, busyIds: Set<String>) {
    val pkgsRoot = File(cacheRoot, "pkgs"); if (!pkgsRoot.exists()) return
    pkgsRoot.listFiles()?.filter { d ->
        d.isDirectory && okIds.any { id -> d.name == id || d.name.startsWith("$id-") } &&
            busyIds.none { id -> d.name == id || d.name.startsWith("$id-") }
    }?.forEach { it.deleteRecursively() }
}

/**
 * Sibling-app cache cleanup must never delete a file another app is using: a tmp being
 * written, an APK being verified, or a finished APK waiting to install. Only expired
 * files (untouched for 7 days) that are not protected are dropped; a file in active use
 * has a fresh mtime and its owner also passes it in [protectedNames], so concurrent
 * downloads of sibling apps cannot delete each other's work. The kept app's own stale
 * finished/partial files expire the same way.
 */
fun cleanupOpenAppCache(dir: File, keep: File, protectedNames: Set<String> = emptySet(),
                        nowMs: Long = System.currentTimeMillis()) {
    if (!dir.exists()) return
    val staleMs = 7L * 24 * 3600 * 1000
    dir.listFiles()?.filter { f ->
        f.isFile && f.name !in protectedNames && nowMs - f.lastModified() > staleMs
    }?.forEach { it.delete() }
}
