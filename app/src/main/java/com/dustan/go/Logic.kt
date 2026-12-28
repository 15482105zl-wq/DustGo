package com.dustan.go

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

enum class Status { OK, OUTDATED, MISSING, MISMATCH, DISABLED, UNKNOWN, UNVERIFIED }

data class ComponentDef(val id: String, val name: String, val pkg: String, val desc: String)
val COMPONENTS = listOf(
    ComponentDef("gsf", "服务框架", "com.google.android.gsf", "谷歌服务的基础，先装它。"),
    ComponentDef("gms", "Play 服务", "com.google.android.gms", "谷歌应用运行靠它，第二个装。"),
    ComponentDef("vending", "Play 商店", "com.android.vending", "下载谷歌应用的地方，最后装。"),
    ComponentDef("gbox", "华为 Gbox 辅助", "com.gbox.android", "华为 / 荣耀手机走 Gbox，不装三件套"),
    ComponentDef("gspace", "GSpace 辅助", "com.gspace.android", "备选沙盒，有广告"),
)

/** Huawei dialog direct-download entries, in display order (GBox first, GSpace backup). */
val HUAWEI_COMPONENTS = COMPONENTS.drop(3)

/** API level -> Android release major; 0 = not yet adapted (SDK > 37), 11 = below minimum. */
fun androidRelease(sdk: Int): Int = when (sdk) { 31, 32 -> 12; 33 -> 13; 34 -> 14; 35 -> 15; 36 -> 16; 37 -> 17; else -> if (sdk < 31) 11 else 0 }

fun leadingInt(v: String?): Int? = v?.trim()?.takeWhile { it.isDigit() }?.toIntOrNull()

data class InstalledInfo(val version: String?, val enabled: Boolean)

/**
 * Judge one component.
 * gsf: versionName is the Android release it was built for; must equal device release.
 * others: compare dotted version with recommended from config (null = cannot compare, never claim OK).
 */
fun evaluate(id: String, installed: InstalledInfo?, sdk: Int, recommended: String?): Pair<Status, String> {
    if (installed == null) return Status.MISSING to "没装"
    if (!installed.enabled) return Status.DISABLED to "已停用，去开启"
    val v = installed.version
    if (v.isNullOrBlank()) return Status.UNKNOWN to "版本未知"
    if (id == "gsf") {
        val built = leadingInt(v) ?: return Status.UNKNOWN to "版本未知 · $v"
        val rel = androidRelease(sdk)
        if (rel == 0) return Status.UNKNOWN to "暂未适配当前安卓版本"
        return if (built != rel) Status.MISMATCH to "版本与安卓 $rel 不匹配"
        else Status.OK to "已装 · $v"
    }
    if (id == "gbox") return Status.OK to "已装 · $v"
    if (recommended == null) return Status.UNVERIFIED to "已装 · $v，暂时无法比对版本"
    if (compareVersion(v, recommended) < 0)
        return Status.OUTDATED to "版本偏旧 · $v，建议更新到 $recommended"
    return Status.OK to "已装 · $v"
}

fun compareVersion(a: String, b: String): Int {
    val pa = a.split('.').map { it.takeWhile { c -> c.isDigit() }.toIntOrNull() ?: 0 }
    val pb = b.split('.').map { it.takeWhile { c -> c.isDigit() }.toIntOrNull() ?: 0 }
    for (i in 0 until maxOf(pa.size, pb.size)) {
        val d = (pa.getOrElse(i) { 0 }) - (pb.getOrElse(i) { 0 })
        if (d != 0) return d
    }
    return 0
}

/**
 * Summary wording: only genuinely missing/outdated/mismatched count as 缺项.
 * UNVERIFIED/UNKNOWN (config not loaded / version unreadable) and DISABLED are
 * explained separately and never counted as missing.
 */
fun summary(statuses: List<Status>, huaweiLike: Boolean = false): String {
    val bad = statuses.count { it == Status.MISSING || it == Status.OUTDATED || it == Status.MISMATCH }
    val unverified = statuses.count { it == Status.UNVERIFIED || it == Status.UNKNOWN }
    val disabled = statuses.count { it == Status.DISABLED }
    if (huaweiLike) return when {
        bad == 0 && disabled == 0 && unverified == 0 -> "Gbox 已装好。可以点连通测试确认能不能打开谷歌。"
        disabled > 0 -> "Gbox 已停用，请到手机「设置 → 应用」里找到它并开启，开启后回来复检。"
        bad > 0 -> "华为 / 荣耀手机走 Gbox，点下面一步步装，装完回来自动复检打勾。"
        else -> "Gbox 已装，暂时无法比对版本（安装包清单还没读到），清单读到后会自动复检。"
    }
    val parts = mutableListOf<String>()
    if (bad > 0) parts += "还差 $bad 项，点下面一步步补齐，装完回来自动复检打勾"
    if (disabled > 0) parts += "有 $disabled 项已停用，请到手机「设置 → 应用」里开启，不用重新下载"
    if (unverified > 0) parts += "有 $unverified 项暂时无法比对版本（安装包清单还没读到或版本读不出），不算缺失，清单读到后会自动复检"
    if (parts.isEmpty()) return "三件套齐全，版本匹配。可以点连通测试确认能不能打开谷歌。"
    return parts.joinToString("；") + "。"
}

/** Download button only for genuinely missing/outdated/mismatched (or unreadable version). */
fun shouldShowDownload(status: Status): Boolean = when (status) {
    Status.MISSING, Status.OUTDATED, Status.MISMATCH, Status.UNKNOWN -> true
    Status.OK, Status.UNVERIFIED, Status.DISABLED -> false
}

/** What tapping 立即更新 must do: known version restored from prefs has no APK urls yet. */
enum class UpdateAction { NONE, FETCH_THEN_DOWNLOAD, DOWNLOAD }
fun updateAction(info: ReleaseInfo?, currentVersion: String): UpdateAction = when {
    info == null || compareVersion(info.version, currentVersion) <= 0 -> UpdateAction.NONE
    info.apkUrls.isEmpty() -> UpdateAction.FETCH_THEN_DOWNLOAD
    else -> UpdateAction.DOWNLOAD
}

/** Known newer version (not dismissed for this version) pops the dialog on launch, throttle or not. */
fun shouldShowKnownUpdateDialog(knownVersion: String?, currentVersion: String, dismissedVersion: String?): Boolean =
    !knownVersion.isNullOrBlank() && compareVersion(knownVersion, currentVersion) > 0 &&
        dismissedVersion != knownVersion

/**
 * Serial gate: at most one holder runs at a time, even across cancel+restart.
 * A cancelled holder releases the lock as it unwinds; a cancelled waiter never enters.
 * One gate per package id, one separate gate for self-update.
 */
class SerialGate {
    private val mutex = Mutex()
    suspend fun <T> run(block: suspend () -> T): T = mutex.withLock { block() }
}

/**
 * Update dialog after a check: manual checks always pop; auto checks pop unless the
 * user dismissed this version for good or tapped 稍后提示 earlier in this launch
 * (next launch pops again via the known-version path).
 */
fun shouldShowUpdateDialog(auto: Boolean, dismissedThisVersion: Boolean, snoozedThisLaunch: Boolean): Boolean =
    !auto || (!dismissedThisVersion && !snoozedThisLaunch)

/** Generation guard: a restarted task invalidates the previous one's state writes. */
class GenerationGuard {
    @Volatile private var gen = 0
    @Synchronized fun next(): Int = ++gen
    fun isCurrent(g: Int): Boolean = g == gen
}

/** Only https download urls are ever used. */
fun httpsOnly(urls: List<String>): List<String> = urls.filter { it.startsWith("https://") }

fun hostOf(url: String): String = url.removePrefix("https://").removePrefix("http://")
    .substringBefore('/').substringBefore(':')

/** Put urls on the last-successful host first (stable), so a dead source is not retried per chunk. */
fun orderUrls(urls: List<String>, preferredHost: String?): List<String> {
    val https = httpsOnly(urls)
    if (preferredHost.isNullOrBlank()) return https
    return https.sortedByDescending { hostOf(it) == preferredHost }
}

/**
 * A config is usable only if it carries the core components and every package/chunk
 * has a non-empty sha256 and size > 0; anything missing falls through to the next source.
 */
fun isValidConfig(entries: List<PkgEntry>): Boolean {
    if (entries.isEmpty()) return false
    val ids = entries.map { it.id }.toSet()
    if (!ids.containsAll(listOf("gsf", "gms", "vending"))) return false
    return entries.all { e ->
        e.sha256.isNotBlank() && e.size > 0 && e.chunks.isNotEmpty() &&
            e.chunks.all { c -> c.sha256.isNotBlank() && c.size > 0 && httpsOnly(c.urls).isNotEmpty() }
    }
}

/** jsDelivr serves the same gh path from three hosts; expand a cdn url to all three. */
val JSDELIVR_HOSTS = listOf("cdn.jsdelivr.net", "fastly.jsdelivr.net", "gcore.jsdelivr.net")
fun expandJsDelivr(url: String): List<String> =
    if ("cdn.jsdelivr.net" in url) JSDELIVR_HOSTS.map { url.replace("cdn.jsdelivr.net", it) }
    else listOf(url)

/** play.googleapis.com/generate_204 measured 204 on a working Google network (2026-12-28, curl). */
fun playProbeOk(code: Int): Boolean = code == 204

enum class Brand { VIVO, HUAWEI, OTHER }
fun brandOf(manufacturer: String, brand: String): Brand {
    val s = (manufacturer + " " + brand).lowercase()
    return when {
        "vivo" in s || "iqoo" in s -> Brand.VIVO
        "huawei" in s || "honor" in s -> Brand.HUAWEI
        else -> Brand.OTHER
    }
}

/** Free subscription expires on the 1st: remind on the 1st and in the last 3 days of a month. Wording stays neutral. */
fun expiryReminder(dayOfMonth: Int, daysInMonth: Int): String? = when {
    dayOfMonth == 1 -> "今天是 1 号，本月免费订阅需要重新领取，请回站内领取当月链接。"
    dayOfMonth > daysInMonth - 3 -> "免费订阅每月 1 号到期，到期后请回站内重新领取当月链接。"
    else -> null
}

data class ChunkMeta(val size: Long, val sha256: String, val urls: List<String>)
data class PkgEntry(val id: String, val version: String, val size: Long, val sha256: String,
                    val chunks: List<ChunkMeta>, val android: Int?)

/** Parse config/packages.json (v2 chunk objects; legacy string chunks still accepted). Throws on malformed JSON. */
fun parseConfig(json: String): List<PkgEntry> {
    val arr = JSONObject(json).optJSONArray("packages") ?: return emptyList()
    val out = mutableListOf<PkgEntry>()
    for (i in 0 until arr.length()) {
        val o = arr.optJSONObject(i) ?: continue
        val id = o.optString("id"); if (id.isBlank()) continue
        val chunks = mutableListOf<ChunkMeta>()
        val ca = o.optJSONArray("chunks")
        if (ca != null) for (j in 0 until ca.length()) {
            val c = ca.opt(j)
            when (c) {
                is String -> chunks += ChunkMeta(0, "", listOf(c))
                is JSONObject -> {
                    val urls = mutableListOf<String>()
                    val ua = c.optJSONArray("urls")
                    if (ua != null) for (k in 0 until ua.length()) ua.optString(k).takeIf { it.isNotBlank() }?.let(urls::add)
                    if (urls.isNotEmpty()) chunks += ChunkMeta(c.optLong("size"), c.optString("sha256"), urls)
                }
            }
        }
        out += PkgEntry(id, o.optString("version"), o.optLong("size"), o.optString("sha256"),
            chunks, if (o.has("android")) o.optInt("android") else null)
    }
    return out
}

/** Pick the package entry for this device: gsf must carry an android field matching this release exactly. */
fun pickEntry(entries: List<PkgEntry>, id: String, sdk: Int): PkgEntry? =
    if (id == "gsf") entries.firstOrNull { it.id == id && it.android != null && it.android == androidRelease(sdk) }
    else entries.firstOrNull { it.id == id && (it.android == null || it.android == androidRelease(sdk)) }

/** Pinned signer certificate SHA-256 fingerprints, extracted from the packages we distribute. */
val PINNED_CERTS: Map<String, Set<String>> = mapOf(
    // Google Inc. Android signer + rotated signer (both present in gsf/gms/vending packages)
    "gsf" to setOf("f0fd6c5b410f25cb25c3b53346c8972fae30f8ee7411df910480ad6b2d60db83",
                   "7ce83c1b71f3d572fed04c8d40c5cb10ff75e6d87d9df6fbd53f0468c2905053"),
    "gms" to setOf("f0fd6c5b410f25cb25c3b53346c8972fae30f8ee7411df910480ad6b2d60db83",
                   "7ce83c1b71f3d572fed04c8d40c5cb10ff75e6d87d9df6fbd53f0468c2905053"),
    "vending" to setOf("f0fd6c5b410f25cb25c3b53346c8972fae30f8ee7411df910480ad6b2d60db83",
                   "7ce83c1b71f3d572fed04c8d40c5cb10ff75e6d87d9df6fbd53f0468c2905053"),
    "gbox" to setOf("2f1a26c7225d085cde5267dc91556dd2c7d19bdc8cffee58e95bbfd39ac697ae"),
    "gspace" to setOf("f2a709425d4aed49167a01f935ba8854015fe208663f0618531fde413d4dea0d"),
)
val EXPECTED_PKG = mapOf("gsf" to "com.google.android.gsf", "gms" to "com.google.android.gms",
    "vending" to "com.android.vending", "gbox" to "com.gbox.android", "gspace" to "com.gspace.android")

/** Install gate: archive package name must match and every current signer must be pinned for this id. */
fun verifyPackage(id: String, archivePkg: String?, certSha256: List<String>): Boolean {
    val pinned = PINNED_CERTS[id] ?: return false
    if (archivePkg != EXPECTED_PKG[id]) return false
    if (certSha256.isEmpty()) return false
    return certSha256.all { it.lowercase() in pinned }
}

/** Self-update gate: same package, signer identical to the running app's signer set. */
fun verifySelfUpdate(archivePkg: String?, certSha256: List<String>, ownCertSha256: List<String>): Boolean =
    archivePkg == "com.dustan.go" && certSha256.isNotEmpty() && ownCertSha256.isNotEmpty() &&
        certSha256.map { it.lowercase() }.toSet() == ownCertSha256.map { it.lowercase() }.toSet()

fun sha256Hex(file: File): String {
    val d = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { val buf = ByteArray(1 shl 16)
        while (true) { val n = it.read(buf); if (n < 0) break; d.update(buf, 0, n) } }
    return d.digest().joinToString("") { "%02x".format(it) }
}

/** A cached chunk is reusable only if size and hash both match the manifest (when known). */
fun chunkValid(file: File, meta: ChunkMeta): Boolean {
    if (!file.exists() || file.length() == 0L) return false
    if (meta.size > 0 && file.length() != meta.size) return false
    if (meta.sha256.isNotEmpty() && !sha256Hex(file).equals(meta.sha256, true)) return false
    return true
}

fun cacheDirName(entry: PkgEntry): String = "${entry.id}-${entry.sha256.take(12)}"

/** Bytes still needed on disk: chunks + assembled APK ≈ 2× package, minus valid chunks already held. */
fun spaceShortfall(entry: PkgEntry, validChunkBytes: Long, freeBytes: Long): Long {
    val need = entry.size * 2 - validChunkBytes
    return if (freeBytes >= need) 0 else need - freeBytes
}

/** Daily auto update check gate. */
fun shouldAutoCheck(lastCheckMs: Long, snoozeUntilMs: Long, nowMs: Long): Boolean =
    nowMs >= snoozeUntilMs && nowMs - lastCheckMs >= 24L * 60 * 60 * 1000

data class ReleaseInfo(val version: String, val pageUrl: String, val apkUrls: List<String>,
                       val apkSize: Long, val apkSha256: String = "")

/** Parse GitHub releases/latest JSON; null when tag or APK asset is missing (caller shows 检查失败). */
fun parseRelease(json: String): ReleaseInfo? {
    val o = JSONObject(json)
    val tag = o.optString("tag_name").removePrefix("v").trim()
    if (tag.isBlank()) return null
    val assets = o.optJSONArray("assets") ?: return null
    for (i in 0 until assets.length()) {
        val a = assets.optJSONObject(i) ?: continue
        if (a.optString("name").endsWith(".apk")) {
            val urls = listOf(a.optString("browser_download_url"), a.optString("url")).filter { it.isNotBlank() }
            if (urls.isEmpty()) return null
            return ReleaseInfo(tag, o.optString("html_url"), urls, a.optLong("size"))
        }
    }
    return null
}

/**
 * Parse mirror-branch update index ({version,size,sha256,file?}); APK urls span the three
 * jsDelivr hosts + GitHub raw + Release asset. The mirror APK name carries the version
 * (dustgo-<version>.apk) so a stale CDN cache of the previous release can never be served
 * under the new name; old clients ignore the extra index field and keep using dustgo.apk,
 * which CI still updates alongside. Missing size/sha256 rejects the index outright:
 * same-version mirror results outrank the GitHub API, and a hash-less index would
 * silently skip download verification.
 */
fun parseUpdateIndex(json: String): ReleaseInfo? {
    val o = JSONObject(json)
    val version = o.optString("version").removePrefix("v").trim()
    val size = o.optLong("size"); val sha = o.optString("sha256").trim()
    if (version.isBlank() || size <= 0 || sha.isBlank()) return null
    val file = o.optString("file").trim()
        .takeIf { it.matches(Regex("dustgo-[A-Za-z0-9.]+\\.apk")) } ?: "dustgo-$version.apk"
    val urls = expandJsDelivr("https://cdn.jsdelivr.net/gh/15482105zl-wq/DustGo@mirror/$file") +
        listOf("https://raw.githubusercontent.com/15482105zl-wq/DustGo/mirror/$file",
               "https://github.com/15482105zl-wq/DustGo/releases/download/v$version/DustGo-v$version.apk")
    return ReleaseInfo(version, "https://github.com/15482105zl-wq/DustGo/releases/tag/v$version",
        urls, size, sha)
}

/** Highest version wins; ties go to the result with more download addresses. */
fun pickLatestRelease(infos: List<ReleaseInfo>): ReleaseInfo? =
    infos.maxWithOrNull { a, b ->
        val c = compareVersion(a.version, b.version)
        if (c != 0) c else a.apkUrls.size - b.apkUrls.size
    }

/** Connectivity failure wording by cause. */
fun connectError(kind: String): String = when (kind) {
    "dns" -> "测速不通过（域名解析失败），请确认加速已开启、节点已选好后重试。"
    "timeout" -> "测速不通过（连接超时），请确认加速已开启、节点已选好后重试。"
    "ssl" -> "测速不通过（证书校验失败），请确认加速已开启、节点已选好后重试。"
    else -> "测速不通过，请确认加速已开启、节点已选好后重试。"
}
