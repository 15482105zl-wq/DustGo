package com.dustan.go

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

enum class Status { OK, OUTDATED, MISSING, MISMATCH, DISABLED, UNKNOWN, UNVERIFIED }

/** 问题反馈入口：互助专区直达地址，各开源应用统一。 */
const val FEEDBACK_URL = "https://dustan.lovable.app/vip?forum=1"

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

data class OpenAppChunk(val name: String, val size: Long, val sha256: String, val ref: String)
data class OpenApp(val id: String, val name: String, val pkg: String, val desc: String,
                   val downloadUrl: String, val sourceUrl: String, val size: Long,
                   val sha256: String, val certSha256: Set<String>, val version: String,
                   val abi: String? = null,
                   /** Domestic mirror addresses for this exact build, tried before GitHub. */
                   val mirrorUrls: List<String> = emptyList(),
                   /** DustOra chunked mirror (jsDelivr single-file cap), tried before GitHub. */
                   val mirrorChunks: List<OpenAppChunk> = emptyList())

/** Sibling open-source apps shown in About. Download runs in-app (progress + installer); the latest formal release is resolved dynamically at download time, these pinned values are only the offline fallback. Copy never pins a version number. */
val OPEN_APPS = listOf(
    OpenApp(
        "dustora", "DustOra", "com.dustan.dustora",
        "本地 AI 输入法：九键、14 键、26 键，离线语音、手写、整句联想，模型按需下载。安卓 9.0+。开源免费",
        "https://github.com/15482105zl-wq/DustOra/releases/download/2.0.67/DustOra-2.0.67-arm64-v8a.apk",
        "https://github.com/15482105zl-wq/DustOra", 87542284,
        "e0ea7b61fb630ffaf9390b2de5a603208021194ab1618441bee591c354d3bbcf",
        setOf("c95a5636c8092fc4e51130e6d6cf9e907e08e85590026ced3e5f5aac691bb563"), "2.0.67", "arm64-v8a",
    ),
    OpenApp(
        "dustskip", "DustSkip", "com.dustan.skipread",
        "跳广告、通知朗读、Dust岛、来电免打扰、运营商静默（部分品牌）安卓8.0+；跳广告无障碍，来电、运营商需Shizuku，运营商需安卓13+。开源免费",
        "https://github.com/15482105zl-wq/DustSkip/releases/download/v1.7.45/dustskip-v1.7.45.apk",
        "https://github.com/15482105zl-wq/DustSkip", 5458454,
        "91af557bc65765263858cf557a6f36e14f84ba59c63354279f0d2fac6c6d6310",
        setOf("a33024ce21dbac49fc7c23da9f1c7d1fbde188770b3bf24be6311c056fc6770e"), "1.7.45",
    ),
    OpenApp(
        "dustspeak", "DustSpeak", "com.dustan.speak",
        "通知朗读：来通知就念，只念勾选的应用，忙时不用看手机；记录只存本机。安卓 8.0+，需通知读取权限；与 DustSkip 朗读二选一。开源免费",
        "https://github.com/15482105zl-wq/DustSpeak/releases/download/v1.0.22/DustSpeak-1.0.22.apk",
        "https://github.com/15482105zl-wq/DustSpeak", 6710531,
        "aa1cda3042b53aa1c0866f491d0f9370af50bc4f2cfb388bd0f476d72d905cfa",
        setOf("8526a9d3ef728d0952caf56f946a420be48e082cca55025f712a418f47c6af71"), "1.0.22",
    ),
)

/**
 * Open-source dialog download button label, same states as DustSkip:
 * resolving, downloading with percent, downloaded (install), idle.
 */
/** Card bottom-left: version and package size, pinned fallback included. */
fun openAppVersionSize(version: String, size: Long): String {
    val sizeText = if (size >= 1_000_000L) {
        val tenths = (size * 10 + 500_000L) / 1_000_000L
        "${tenths / 10}.${tenths % 10} MB"
    } else "${(size + 999L) / 1000L} KB"
    return "v$version · $sizeText"
}

/** Card title, DustOra dialog style: name, version and size on one line. */
fun openAppTitle(name: String, version: String, size: Long): String =
    name + " " + openAppVersionSize(version, size)

fun openAppDownloadLabel(busy: Boolean, fraction: Float, ready: Boolean): String = when {
    busy && fraction > 0f -> "正在下载 ${(fraction.coerceIn(0f, 1f) * 100).toInt()}%"
    busy -> "正在查找下载…"
    ready -> "安装"
    else -> "下载安装包"
}

/**
 * One open-source download at a time, same as DustSkip: while any sibling
 * app is busy, starting another is refused (its button is disabled too).
 */
fun canStartOpenAppDownload(appId: String, busyAppIds: Set<String>): Boolean =
    busyAppIds.isEmpty() || busyAppIds == setOf(appId)

/** Release page opened when an in-app download fails, same as DustSkip. */
fun openAppReleasePageUrl(app: OpenApp): String = app.sourceUrl + "/releases/latest"


/** GitHub API latest-release address for a sibling app, derived from its source repo. */
fun openAppLatestApiUrl(app: OpenApp): String =
    "https://api.github.com/repos/" + app.sourceUrl.removePrefix("https://github.com/") + "/releases/latest"

/** Domestic mirror index for a sibling app (jsDelivr hosts first, raw last). */
fun openAppMirrorIndexUrls(app: OpenApp): List<String> {
    val repo = app.sourceUrl.removePrefix("https://github.com/")
    val path = if (app.id == "dustora") "update/latest.json" else "update/index.json"
    return OPEN_APP_JSDELIVR_HOSTS.map { "https://$it/gh/$repo@main/$path" } +
        "https://raw.githubusercontent.com/$repo/main/$path"
}

/** Expected GitHub asset address for [version]; mirror indexes must match it exactly. */
fun openAppExpectedUrl(app: OpenApp, version: String): String = when (app.id) {
    "dustora" -> app.sourceUrl + "/releases/download/" + version +
        "/DustOra-" + version + "-arm64-v8a.apk"
    "dustskip" -> app.sourceUrl + "/releases/download/v" + version +
        "/dustskip-v" + version + ".apk"
    else -> app.sourceUrl + "/releases/download/v" + version +
        "/DustSpeak-" + version + ".apk"
}

/** Mirror single-file address (Skip/Speak mirror branch), expanded over jsDelivr hosts. */
fun openAppMirrorFileUrls(app: OpenApp): List<String> = when (app.id) {
    "dustskip" -> OPEN_APP_JSDELIVR_HOSTS.map {
        "https://$it/gh/15482105zl-wq/DustSkip@mirror/dustskip.apk" }
    "dustspeak" -> OPEN_APP_JSDELIVR_HOSTS.map {
        "https://$it/gh/15482105zl-wq/DustSpeak@mirror/dustspeak.apk" }
    else -> emptyList()
}

/** Chunk addresses on the four jsDelivr hosts, pinned to the shard commit. */
fun openAppChunkUrls(chunk: OpenAppChunk): List<String> =
    OPEN_APP_JSDELIVR_HOSTS.map { "https://$it/gh/15482105zl-wq/DustOra@${chunk.ref}/${chunk.name}" }

/**
 * Pinned DustOra fallback chunks by mirror branch name (no per-chunk hash known
 * offline; the whole-APK hash still gates). Only used when both the mirror
 * index and GitHub are unreachable; a newer mirror build fails the hash and
 * the caller falls through to the GitHub asset.
 */
fun openAppPinnedChunks(app: OpenApp): List<OpenAppChunk> {
    if (app.id != "dustora") return emptyList()
    val chunkSize = 8L * 1024 * 1024
    val count = ((app.size + chunkSize - 1) / chunkSize).toInt()
    if (count !in 1..64) return emptyList()
    return (0 until count).map { i ->
        val size = minOf(chunkSize, app.size - i * chunkSize)
        OpenAppChunk(app.version + "/part-" + i.toString().padStart(3, '0') + ".bin",
            size, "", "update-mirror-" + (i / 5 + 1))
    }
}

/** Download order: domestic mirror first, GitHub asset last. */
fun openAppDownloadUrls(app: OpenApp): List<String> =
    (app.mirrorUrls.ifEmpty { openAppMirrorFileUrls(app) } + app.downloadUrl).distinct()

/**
 * Parse a sibling mirror index (DustOra latest.json / Skip+Speak index.json).
 * Version must be formal and not older than pinned, size/hash sane, GitHub
 * address exact for that version, mirror data strictly validated (chunk sizes
 * sum to the APK, names/refs pinned, shard totals under the jsDelivr cap).
 * Anything off returns null; caller tries GitHub, then the pinned fallback.
 */
fun parseOpenAppMirrorIndex(app: OpenApp, json: String): OpenApp? = try {
    if (!jsonDepthOk(json)) null else {
    val o = JSONObject(json)
    val version = (o.optString("version").ifBlank { o.optString("versionName") }).trim()
    if (!isFormalVersion(version) || compareVersion(version, app.version) < 0) null
    else if (app.id == "dustora") {
        val assets = o.optJSONArray("assets")
        var found: OpenApp? = null
        if (assets != null) for (i in 0 until assets.length()) {
            val a = assets.optJSONObject(i) ?: continue
            val name = a.optString("name")
            if (name != "DustOra-$version-arm64-v8a.apk") continue
            val size = a.optLong("size")
            val sha = a.optString("sha256").trim().lowercase()
            if (size !in 1..MAX_APK_SIZE || !isSha256Hex(sha)) continue
            val mirror = a.optJSONObject("mirror")
            val chunkSize = mirror?.optLong("chunkSize") ?: 0L
            val chunksJson = mirror?.optJSONArray("chunks")
            var chunks: List<OpenAppChunk> = emptyList()
            if (mirror != null && chunksJson != null && chunkSize in 1..20_000_000L &&
                chunksJson.length() in 1..64) {
                val parsed = mutableListOf<OpenAppChunk>()
                var ok = true
                for (j in 0 until chunksJson.length()) {
                    val c = chunksJson.optJSONObject(j)
                    val cname = c?.optString("name") ?: ""
                    val csize = c?.optLong("size") ?: 0L
                    val csha = c?.optString("sha256")?.trim()?.lowercase() ?: ""
                    val ref = c?.optString("ref")?.trim()?.lowercase() ?: ""
                    if (cname != version + "/part-" + j.toString().padStart(3, '0') + ".bin" ||
                        csize !in 1..20_000_000L || !isSha256Hex(csha) ||
                        !ref.matches(Regex("[0-9a-f]{40}"))) { ok = false; break }
                    parsed += OpenAppChunk(cname, csize, csha, ref)
                }
                if (ok && parsed.sumOf { it.size } == size &&
                    parsed.dropLast(1).all { it.size == chunkSize } &&
                    parsed.groupBy { it.ref }.values.all { s -> s.sumOf { it.size } <= 50_000_000L })
                    chunks = parsed
            }
            found = app.copy(downloadUrl = openAppExpectedUrl(app, version), size = size,
                sha256 = sha, version = version, mirrorChunks = chunks)
            break
        }
        found
    } else {
        val size = o.optLong("fileSize")
        val sha = o.optString("sha256").trim().lowercase()
        val url = o.optString("downloadUrl").trim()
        val mirrorUrl = o.optString("mirrorDownloadUrl").trim()
        val expectedMirror = openAppMirrorFileUrls(app).firstOrNull()
            ?.replace(OPEN_APP_JSDELIVR_HOSTS.first(), "cdn.jsdelivr.net")
        if (size !in 1..MAX_APK_SIZE || !isSha256Hex(sha) ||
            url != openAppExpectedUrl(app, version) ||
            (mirrorUrl.isNotEmpty() && mirrorUrl != expectedMirror)) null
        else app.copy(downloadUrl = url, size = size, sha256 = sha, version = version,
            mirrorUrls = openAppMirrorFileUrls(app))
    }
    }
} catch (e: Exception) { null } catch (e: StackOverflowError) { null }

/** Newest of mirror/GitHub resolutions; mirror wins ties (it carries mirror data). */
fun pickOpenAppResolved(mirror: OpenApp?, github: OpenApp?): OpenApp? = when {
    mirror == null -> github
    github == null -> mirror
    compareVersion(mirror.version, github.version) >= 0 -> mirror
    else -> github.copy(mirrorUrls = openAppMirrorFileUrls(github),
        mirrorChunks = if (github.id == "dustora") openAppPinnedChunks(github) else emptyList())
}

/** A SHA-256 digest is exactly 64 hex chars; anything else is never trusted. */
fun isSha256Hex(s: String?): Boolean =
    s != null && s.length == 64 && s.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

/** Hard ceiling for any single APK we will fetch (largest shipped package is ~325 MB). */
const val MAX_APK_SIZE: Long = 512L * 1024 * 1024
/** Hard ceiling for one config chunk (shipped chunks are 8 MiB). */
const val MAX_CHUNK_SIZE: Long = 32L * 1024 * 1024

/**
 * A formal release version: dotted numbers only, no beta/rc/alpha-style suffix.
 * Suffix versions must never pose as a formal release.
 */
fun isFormalVersion(v: String?): Boolean {
    if (v.isNullOrBlank() || v.length > 32) return false
    val parts = v.trim().split('.')
    if (parts.size !in 1..6) return false
    return parts.all { it.isNotEmpty() && it.length <= 9 && it.all { c -> c.isDigit() } }
}

/** Config versions additionally allow a numeric build suffix (gsf "14-13361510"). */
fun isConfigVersion(v: String?): Boolean {
    if (v.isNullOrBlank() || v.length > 32) return false
    return Regex("""\d+(\.\d+){0,5}(-\d+)?""").matches(v.trim())
}

/** True when the version carries a pre-release style suffix (beta/rc/alpha/...). */
fun hasPrereleaseSuffix(v: String): Boolean {
    val lower = v.lowercase()
    if (isFormalVersion(lower) || Regex("""\d+(\.\d+)*-\d+""").matches(lower)) return false
    return Regex("""(alpha|beta|rc|preview|snapshot|dev|test|debug|pre)""").containsMatchIn(lower) ||
        lower.contains('-') || lower.any { it.isLetter() }
}

/**
 * Reject absurdly nested JSON before the recursive parser sees it: a deep
 * nest must fall through to the next address, never StackOverflowError.
 * Brackets inside strings do not count.
 */
fun jsonDepthOk(json: String, maxDepth: Int = 64): Boolean {
    // Bracket stack, not just a counter: an extra or mismatched closing
    // bracket is malformed on its own, never depth that later brackets
    // could cancel out.
    val stack = ArrayDeque<Char>()
    var inStr = false; var esc = false
    for (ch in json) {
        if (inStr) {
            when { esc -> esc = false; ch == '\\' -> esc = true; ch == '"' -> inStr = false }
        } else when (ch) {
            '"' -> inStr = true
            '{', '[' -> { stack.addLast(ch); if (stack.size > maxDepth) return false }
            '}', ']' -> {
                val open = stack.removeLastOrNull() ?: return false
                if ((ch == '}') != (open == '{')) return false
            }
        }
    }
    return stack.isEmpty() && !inStr
}

/**
 * Resolve the newest formal release dynamically so sibling apps never lag a version
 * behind hardcoded values. Requires: tag not older than the pinned fallback, an APK
 * asset matching the app ABI (when pinned), positive size, a sha256 digest, and an
 * https github.com download url. Anything missing returns null and the caller falls
 * back to the pinned values; signer certs stay pinned regardless of version.
 */
fun parseOpenAppLatest(app: OpenApp, json: String): OpenApp? = try {
    if (!jsonDepthOk(json)) null else {
    val o = JSONObject(json)
    if (o.optBoolean("draft") || o.optBoolean("prerelease")) null
    else {
        val tag = o.optString("tag_name").trim()
        val version = tag.removePrefix("v").trim()
        val assets = o.optJSONArray("assets")
        if (!isFormalVersion(version) || compareVersion(version, app.version) < 0 || assets == null) null
        else {
            var found: OpenApp? = null
            for (i in 0 until assets.length()) {
                val a = assets.optJSONObject(i) ?: continue
                val name = a.optString("name")
                // Asset must be bound to this app and this version, not just any .apk:
                // name carries the app id and the version, no beta/rc/plugin/test flavour.
                val lower = name.lowercase()
                if (!lower.endsWith(".apk") || isTestAssetName(name)) continue
                if (app.id.lowercase() !in lower || version !in name) continue
                if (app.abi != null && app.abi !in name) continue
                val size = a.optLong("size")
                val sha = a.optString("digest").removePrefix("sha256:").trim().lowercase()
                val url = a.optString("browser_download_url")
                if (size <= 0 || size > MAX_APK_SIZE || !isSha256Hex(sha)) continue
                // Exact release-asset address for this tag + asset name, nothing else.
                if (url != app.sourceUrl + "/releases/download/" + tag + "/" + name) continue
                found = app.copy(downloadUrl = url, size = size, sha256 = sha, version = version)
                break
            }
            found
        }
    }
    }
} catch (e: Exception) { null } catch (e: StackOverflowError) { null }

/**
 * Non-formal asset flavours, matched as whole tokens (optional trailing digits),
 * so "latest.apk" is not mistaken for a test build but "app-beta1.apk" is caught.
 */
fun isTestAssetName(name: String): Boolean =
    Regex("(^|[-_.])(test|debug|beta|rc|alpha|preview|snapshot|plugin|dev)\\d*([-_.]|$)")
        .containsMatchIn(name.lowercase())

/** Ready-APK re-verify gate: a blank expected hash never passes. */
fun readyHashOk(expected: String, actual: String?): Boolean =
    expected.isNotBlank() && actual != null && actual.equals(expected, true)

/** API level -> Android release major; 0 = not yet adapted (SDK > 37), 11 = below minimum. */
fun androidRelease(sdk: Int): Int = when (sdk) { 31, 32 -> 12; 33 -> 13; 34 -> 14; 35 -> 15; 36 -> 16; 37 -> 17; else -> if (sdk < 31) 11 else 0 }

fun leadingInt(v: String?): Int? = v?.trim()?.takeWhile { it.isDigit() }?.toIntOrNull()

data class InstalledInfo(val version: String?, val enabled: Boolean,
                         val certSha256: List<String> = emptyList())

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
    // 已装好 requires the pinned signer too: a same-package-name build signed
    // by someone else is not the component we distribute, however new it is.
    fun ok(): Pair<Status, String> {
        val pinned = PINNED_CERTS[id]
        return if (pinned == null || (installed.certSha256.isNotEmpty() &&
                installed.certSha256.all { it.lowercase() in pinned }))
            Status.OK to "已装 · $v"
        else Status.MISMATCH to "签名对不上 · $v，建议卸载后重装"
    }
    if (id == "gsf") {
        val built = leadingInt(v) ?: return Status.UNKNOWN to "版本未知 · $v"
        val rel = androidRelease(sdk)
        if (rel == 0) return Status.UNKNOWN to "暂未适配当前安卓版本"
        return if (built != rel) Status.MISMATCH to "版本与安卓 $rel 不匹配"
        else ok()
    }
    if (id == "gbox") return ok()
    if (recommended == null) return Status.UNVERIFIED to "已装 · $v，暂时无法比对版本"
    if (compareVersion(v, recommended) < 0)
        return Status.OUTDATED to "版本偏旧 · $v，建议更新到 $recommended"
    return ok()
}

/**
 * Version order with suffix awareness: a pre-release suffix (alpha < beta < rc <
 * formal) sorts below the same dotted core, so "1.0.1-beta" never beats "1.0.1".
 * A purely numeric "-<build>" suffix (gsf "14-13361510") counts as an extra
 * numeric segment; "+build" metadata is ignored.
 */
fun compareVersion(a: String, b: String): Int {
    fun parse(v: String): Triple<List<java.math.BigInteger>, Int, java.math.BigInteger> {
        var s = v.trim().removePrefix("v").substringBefore('+')
        var rank = 3 // formal
        var preNum = java.math.BigInteger.ZERO
        val dash = s.indexOf('-')
        if (dash >= 0) {
            val suffix = s.substring(dash + 1).lowercase()
            s = s.substring(0, dash)
            if (suffix.isNotEmpty() && suffix.all { it.isDigit() }) {
                // numeric build suffix: extra core segment, still formal
                val core = s.split('.').map {
                    it.takeWhile { c -> c.isDigit() }.toBigIntegerOrNull() ?: java.math.BigInteger.ZERO } +
                    (suffix.toBigIntegerOrNull() ?: java.math.BigInteger.ZERO)
                return Triple(core, rank, preNum)
            }
            rank = when {
                suffix.startsWith("alpha") || suffix.startsWith("dev") ||
                    suffix.startsWith("snapshot") -> 0
                suffix.startsWith("beta") -> 1
                suffix.startsWith("rc") || suffix.startsWith("pre") -> 2
                else -> 1 // unknown suffix: treat as pre-release, never formal
            }
            preNum = suffix.filter { it.isDigit() }.toBigIntegerOrNull() ?: java.math.BigInteger.ZERO
        }
        val core = s.split('.').map { seg ->
            val digits = seg.takeWhile { it.isDigit() }
            val rest = seg.substring(digits.length).lowercase()
            if (rest.isNotEmpty()) { // attached suffix like "1beta" / "2rc1"
                rank = minOf(rank, when {
                    rest.startsWith("alpha") || rest.startsWith("dev") -> 0
                    rest.startsWith("beta") -> 1
                    rest.startsWith("rc") || rest.startsWith("pre") -> 2
                    else -> 1
                })
                if (preNum == java.math.BigInteger.ZERO)
                    preNum = rest.filter { it.isDigit() }.toBigIntegerOrNull() ?: java.math.BigInteger.ZERO
            }
            // BigInteger: an over-long numeric segment keeps its true order
            // instead of collapsing to 0 and losing to a smaller version.
            digits.toBigIntegerOrNull() ?: java.math.BigInteger.ZERO
        }
        return Triple(core, rank, preNum)
    }
    val (pa, ra, na) = parse(a)
    val (pb, rb, nb) = parse(b)
    for (i in 0 until maxOf(pa.size, pb.size)) {
        val d = pa.getOrElse(i) { java.math.BigInteger.ZERO }
            .compareTo(pb.getOrElse(i) { java.math.BigInteger.ZERO })
        if (d != 0) return d
    }
    if (ra != rb) return ra - rb
    return na.compareTo(nb)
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
 * Global storage reservation pool: concurrent downloads reserve the bytes they
 * still have to write, so two downloads that each fit alone cannot together
 * oversell the free space. Holders shrink their reservation as bytes land on
 * disk (free space already reflects those), and must release in a finally.
 */
class StorageReservations {
    private val held = mutableMapOf<Reservation, Long>()

    inner class Reservation internal constructor(
        private val initial: Long, private val cap: Long = initial) {
        @Volatile var remaining: Long = initial
            private set
        /**
         * Shrink freely; grow only if the whole pool still fits in fresh free
         * space (a restart-from-zero after shrinking must not oversell space
         * another download took meanwhile). Growth may exceed [initial] up
         * to [cap]: a resume that held bytes on disk only reserved the
         * remainder, but a 416/full restart deletes the partial and must
         * re-reserve the whole file — capping at the initial remainder
         * silently under-counted those writes. Returns false when growth
         * is refused; the caller must fail the download, not write anyway.
         */
        fun update(newRemaining: Long, freeBytes: () -> Long = { Long.MAX_VALUE }): Boolean {
            synchronized(this@StorageReservations) {
                if (this !in held) return false
                val target = newRemaining.coerceIn(0, cap)
                if (target > remaining) {
                    val others = held.entries.filter { it.key !== this }.sumOf { it.value }
                    if (target > freeBytes() - others) return false
                }
                remaining = target; held[this] = remaining
                return true
            }
        }
        fun release() {
            synchronized(this@StorageReservations) { held.remove(this); remaining = 0 }
        }
    }

    /**
     * Reserve [need] future-write bytes against [freeBytes]; null when it
     * does not fit. [cap] is the most this reservation may later grow to
     * (full file size when [need] is only the remainder after a held
     * partial); growth past [need] is re-checked against fresh free space
     * in [Reservation.update], never granted up front.
     */
    fun tryAcquire(need: Long, freeBytes: Long, cap: Long = need): Reservation? {
        val capClamped = cap.coerceAtLeast(need.coerceAtLeast(0))
        if (need <= 0) return Reservation(0, capClamped)
            .also { synchronized(this) { held[it] = 0 } }
        if (freeBytes < 0 || need > freeBytes) return null
        synchronized(this) {
            val others = held.values.fold(0L) { acc, v -> if (acc > freeBytes) acc else acc + v }
            if (need > freeBytes - others) return null
            return Reservation(need, capClamped).also { held[it] = need }
        }
    }

    fun totalReserved(): Long = synchronized(this) { held.values.sum() }
}

/** Exponential retry backoff for round [round] (1-based): 0.5s, 1s, 2s, ... capped 8s. */
fun retryBackoffMs(round: Int): Long =
    (500L shl (round - 1).coerceIn(0, 4)).coerceAtMost(8_000L)

/**
 * Rounds a multi-source single-file download may take. A source holding a bound
 * partial that drops transiently breaks to the next round to resume from itself,
 * so each source can eat one extra round before the following sources are even
 * tried: with 6 self-update addresses a fixed cap of 4 starved the tail sources
 * (never attempted, yet reported failed). Cap is therefore sourceCount + 1
 * (every source gets its two bound-partial attempts, tail included), min 4.
 */
fun maxDownloadRounds(sourceCount: Int): Int = maxOf(4, sourceCount + 1)

/**
 * Whether a refresh finding [installed] should cancel/clear a sibling download.
 * While busy with an unresolved target (dynamic latest not yet known) or a
 * target newer than the installed build, never cancel: installed == pinned
 * must not kill a download of a newer dynamic release. Only an install at or
 * above the actual target (ready version, else resolved target, else pinned
 * when not busy) makes the task obsolete.
 */
fun shouldClearOpenAppForInstalled(installed: String?, busy: Boolean,
                                   readyVersion: String, targetVersion: String,
                                   pinnedVersion: String): Boolean {
    if (installed.isNullOrBlank()) return false
    val target = readyVersion.ifBlank { targetVersion }
    if (busy && target.isBlank()) return false
    return compareVersion(installed, target.ifBlank { pinnedVersion }) >= 0
}

/** Cache file names of a sibling app that cleanup must never delete while in use:
 *  the APK, its partial tmp, and the resume sidecar binding that tmp. */
fun openAppCacheNames(id: String): List<String> =
    listOf("$id.apk", "$id.apk.tmp", "$id.apk.tmp.src")

/**
 * Parse a Retry-After header (delta-seconds or HTTP-date) into a wait in ms,
 * capped at 30s; null when absent/unparseable. [nowMs] is injectable for tests.
 */
fun retryAfterMs(header: String?, nowMs: Long = System.currentTimeMillis()): Long? {
    val h = header?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    h.toLongOrNull()?.let { return (it.coerceIn(0, 30) * 1000L) }
    return try {
        val fmt = java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", java.util.Locale.US)
        fmt.timeZone = java.util.TimeZone.getTimeZone("GMT")
        val at = fmt.parse(h)?.time ?: return null
        (at - nowMs).coerceIn(0, 30_000L)
    } catch (e: Exception) { null }
}

/**
 * Update dialog after a check: manual checks always pop; auto checks pop unless the
 * user dismissed this version for good or tapped 稍后提示 earlier in this launch
 * (next launch pops again via the known-version path).
 */
fun shouldShowUpdateDialog(auto: Boolean, dismissedThisVersion: Boolean, snoozedThisLaunch: Boolean): Boolean =
    !auto || (!dismissedThisVersion && !snoozedThisLaunch)

/**
 * Self-update phases are single-flight: a check, a download and an install
 * verify may never overlap. In particular download/install must not start
 * while a check is in flight, or the old package installs before the check
 * can reveal a newer one.
 */
fun canStartUpdatePhase(checking: Boolean, downloading: Boolean, installing: Boolean): Boolean =
    !checking && !downloading && !installing

/**
 * Tracks live connections so a caller can disconnect them all at once (coroutine
 * cancellation alone cannot interrupt a blocking socket read). Registration is
 * race-free against [closeAndDisconnectAll]: a connection registered after close
 * is disconnected immediately instead of slipping past the sweep, and [register]
 * returns false so the caller abandons it. Disconnects run on the caller's thread;
 * callers on the main thread must hop to IO first.
 */
class ConnTracker<T>(private val disconnect: (T) -> Unit) {
    private val conns = mutableSetOf<T>()
    private var closed = false

    fun register(conn: T): Boolean {
        synchronized(this) {
            if (!closed) { conns.add(conn); return true }
        }
        runCatching { disconnect(conn) }
        return false
    }

    /** Drop a finished connection so the set never grows with dead entries. */
    fun unregister(conn: T) { synchronized(this) { conns.remove(conn) } }

    fun closeAndDisconnectAll() {
        val snapshot: List<T>
        synchronized(this) {
            if (closed) return
            closed = true
            snapshot = conns.toList(); conns.clear()
        }
        snapshot.forEach { runCatching { disconnect(it) } }
    }
}

/** Generation guard: a restarted task invalidates the previous one's state writes. */
class GenerationGuard {
    @Volatile private var gen = 0
    @Synchronized fun next(): Int = ++gen
    fun isCurrent(g: Int): Boolean = g == gen
}

/** Only https download urls are ever used. */
fun httpsOnly(urls: List<String>): List<String> = urls.filter { it.startsWith("https://") }

/** Only real redirect codes are followed; other 3xx (e.g. 304) go back to the caller. */
fun isRedirectCode(code: Int): Boolean = code in intArrayOf(301, 302, 303, 307, 308)

/** Resolve a redirect Location against the current url; null unless the target stays https. */
fun redirectTarget(current: String, location: String?): String? {
    if (location.isNullOrBlank()) return null
    val target = try { java.net.URL(java.net.URL(current), location.trim()).toString() }
                 catch (e: Exception) { return null }
    return target.takeIf { it.startsWith("https://") }
}

fun hostOf(url: String): String = url.removePrefix("https://").removePrefix("http://")
    .substringBefore('/').substringBefore(':')

/** Put urls on the last-successful host first (stable), so a dead source is not retried per chunk. */
fun orderUrls(urls: List<String>, preferredHost: String?): List<String> {
    val https = httpsOnly(urls)
    if (preferredHost.isNullOrBlank()) return https
    return https.sortedByDescending { hostOf(it) == preferredHost }
}

/** Component ids a config may carry; anything else (incl. path tricks) rejects the config. */
val CONFIG_IDS: Set<String> = COMPONENTS.map { it.id }.toSet()

/**
 * Chunk download addresses are narrowed to our own packages branch on the three
 * jsDelivr hosts + GitHub raw: https only, no userinfo/port/query/fragment,
 * no percent-encoding or dot segments that could smuggle a different path.
 */
fun isAllowedChunkUrl(url: String): Boolean {
    if (url.length > 512) return false
    val uri = try { java.net.URI(url) } catch (e: Exception) { return false }
    if (uri.scheme != "https" || uri.userInfo != null || uri.query != null ||
        uri.fragment != null || uri.port != -1 && uri.port != 443) return false
    val path = uri.path ?: return false
    if ('%' in path || '\\' in path) return false
    if (path.split('/').any { it == "." || it == ".." }) return false
    return when (uri.host) {
        in JSDELIVR_HOSTS -> path.startsWith("/gh/15482105zl-wq/DustGo@packages/") &&
            path.length > "/gh/15482105zl-wq/DustGo@packages/".length
        "raw.githubusercontent.com" -> path.startsWith("/15482105zl-wq/DustGo/packages/") &&
            path.length > "/15482105zl-wq/DustGo/packages/".length
        else -> false
    }
}

/**
 * A config is usable only if it carries the core components and every entry is
 * fully sane: whitelisted id, unique (id, android), formal-ish version, size
 * within caps, 64-hex sha256 for package and every chunk, chunk sizes summing
 * exactly to the package size, and chunk urls on the allowed hosts/paths.
 * Anything off rejects the whole config and the caller falls to the next source,
 * so a compromised/mis-typed config can neither traverse paths nor loop re-downloads.
 */
fun isValidPkgEntry(e: PkgEntry): Boolean =
        e.id in CONFIG_IDS &&
            isConfigVersion(e.version) &&
            e.size in 1..MAX_APK_SIZE &&
            isSha256Hex(e.sha256) &&
            (if (e.id == "gsf") e.android != null && e.android in 12..17
             else e.android == null || e.android in 12..17) &&
            e.chunks.isNotEmpty() && e.chunks.size <= 256 &&
            e.chunks.all { c ->
                c.size in 1..MAX_CHUNK_SIZE && c.size <= e.size &&
                    isSha256Hex(c.sha256) &&
                    c.urls.isNotEmpty() && c.urls.size <= 8 &&
                    c.urls.toSet().size == c.urls.size &&
                    c.urls.all { isAllowedChunkUrl(it) }
            } &&
            // Chunk sizes must sum exactly to the package size (overflow-safe).
            e.chunks.fold(0L) { acc, c -> if (acc > e.size) acc else acc + c.size } == e.size

fun isValidConfig(entries: List<PkgEntry>): Boolean {
    if (entries.isEmpty() || entries.size > 32) return false
    val ids = entries.map { it.id }.toSet()
    if (!ids.containsAll(listOf("gsf", "gms", "vending"))) return false
    // Duplicate (id, android) rows would make pickEntry ambiguous.
    if (entries.map { it.id to it.android }.toSet().size != entries.size) return false
    return entries.all { isValidPkgEntry(it) }
}

/**
 * Newest of several valid configs fetched concurrently: compare component
 * versions in priority order (Play 服务 / 商店 first, then framework, then
 * Huawei helpers); the first candidate wins ties, so callers pass the most
 * authoritative source (GitHub raw) first and a stale CDN cache can never
 * cover a newer raw config just by answering first.
 */
fun pickNewestConfig(candidates: List<List<PkgEntry>>): List<PkgEntry>? {
    if (candidates.isEmpty()) return null
    fun versionOf(entries: List<PkgEntry>, id: String): String =
        entries.filter { it.id == id }
            .maxWithOrNull { a, b -> compareVersion(a.version, b.version) }?.version ?: ""
    val priority = listOf("gms", "vending", "gsf", "gbox", "gspace")
    return candidates.maxWithOrNull { a, b ->
        var d = 0
        for (id in priority) {
            d = compareVersion(versionOf(a, id), versionOf(b, id))
            if (d != 0) break
        }
        if (d != 0) d else a.size.compareTo(b.size)
    }
}

/** jsDelivr serves the same gh path from three hosts; expand a cdn url to all three. */
val JSDELIVR_HOSTS = listOf("cdn.jsdelivr.net", "fastly.jsdelivr.net", "gcore.jsdelivr.net")
/** DustOra mirror order: four hosts, caches disagree so all are tried. */
val OPEN_APP_JSDELIVR_HOSTS = listOf("fastly.jsdelivr.net", "gcore.jsdelivr.net", "testingcf.jsdelivr.net", "cdn.jsdelivr.net")
fun expandJsDelivr(url: String): List<String> =
    if ("cdn.jsdelivr.net" in url) JSDELIVR_HOSTS.map { url.replace("cdn.jsdelivr.net", it) }
    else listOf(url)

/** play.googleapis.com/generate_204 measured 204 on a working Google network (2026-12-28, curl). */
fun playProbeOk(code: Int): Boolean = code == 204

data class ChunkMeta(val size: Long, val sha256: String, val urls: List<String>)
data class PkgEntry(val id: String, val version: String, val size: Long, val sha256: String,
                    val chunks: List<ChunkMeta>, val android: Int?)

/**
 * Parse config/packages.json (v2 chunk objects; legacy string chunks still parsed
 * but rejected by [isValidConfig]). Malformed JSON returns empty, never throws,
 * so the caller falls through to the next config address.
 */
fun parseConfig(json: String): List<PkgEntry> = try {
    if (!jsonDepthOk(json)) emptyList() else {
    val arr = JSONObject(json).optJSONArray("packages")
    if (arr == null || arr.length() > 64) emptyList()
    else {
        val out = mutableListOf<PkgEntry>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id").trim(); if (id.isBlank()) continue
            val chunks = mutableListOf<ChunkMeta>()
            val ca = o.optJSONArray("chunks")
            if (ca != null && ca.length() <= 512) for (j in 0 until ca.length()) {
                when (val c = ca.opt(j)) {
                    is String -> chunks += ChunkMeta(0, "", listOf(c.trim()))
                    is JSONObject -> {
                        val urls = mutableListOf<String>()
                        val ua = c.optJSONArray("urls")
                        if (ua != null && ua.length() <= 16)
                            for (k in 0 until ua.length())
                                ua.optString(k).trim().takeIf { it.isNotBlank() }?.let(urls::add)
                        if (urls.isNotEmpty()) chunks += ChunkMeta(
                            c.optLong("size"),
                            c.optString("sha256").trim().lowercase(),
                            urls.distinct())
                    }
                }
            }
            val androidRaw = o.opt("android")
            val android = when {
                androidRaw == null || androidRaw == JSONObject.NULL -> null
                androidRaw is Number && androidRaw.toDouble() % 1.0 == 0.0 -> androidRaw.toInt()
                else -> -1 // malformed android marker: isValidConfig rejects it
            }
            // A future-Android entry (18+) this build cannot use is skipped
            // on its own; it must never invalidate the whole config for
            // every current device. Malformed markers still reject.
            if (android != null && android > 17) continue
            out += PkgEntry(id, o.optString("version").trim(), o.optLong("size"),
                o.optString("sha256").trim().lowercase(), chunks, android)
        }
        out
    }
    }
} catch (e: Exception) { emptyList() } catch (e: StackOverflowError) { emptyList() }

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

/**
 * Self-update gate with signing-key rotation. Passes only when the archive's
 * current signer is our current signer, or our current signer appears in the
 * archive's verified lineage (rotated forward from us). A merely shared
 * ancestor in both histories, or an archive signed with an older key from our
 * own history, never passes: an old/compromised key must not install.
 */
fun verifySelfUpdate(archivePkg: String?, archiveCurrent: List<String>,
                     archiveHistory: List<String>, ownCurrent: List<String>): Boolean {
    if (archivePkg != "com.dustan.go") return false
    val aCur = archiveCurrent.map { it.lowercase() }.toSet()
    val oCur = ownCurrent.map { it.lowercase() }.toSet()
    if (aCur.isEmpty() || oCur.isEmpty()) return false
    // Same signer set exactly: a multi-signer superset [own, evil] never passes.
    if (aCur == oCur) return true
    // Forward rotation is a single-signer lineage containing our current key.
    if (aCur.size != 1) return false
    val aHist = archiveHistory.map { it.lowercase() }.toSet()
    return oCur.all { it in aHist }
}

/** Installer may pop only in foreground, and for sibling apps only while their dialog is open. */
fun canPopInstaller(foreground: Boolean, isOpenApp: Boolean, dialogOpen: Boolean): Boolean =
    foreground && (!isOpenApp || dialogOpen)

/** Chunk failure kind: short/missing is transient, equal-length bad hash kills the address. */
enum class ChunkFailure { TRANSIENT, DETERMINISTIC }
fun chunkFailureKind(length: Long, metaSize: Long, hashOk: Boolean): ChunkFailure =
    if (hashOk || length < metaSize) ChunkFailure.TRANSIENT else ChunkFailure.DETERMINISTIC

/**
 * Initial download addresses narrowed to our own repos/paths (redirect hops
 * stay https-only): mirror files bound to a formal version name, release
 * assets bound per repo, API asset ids for DustGo only. No query/fragment.
 */
fun isAllowedDownloadUrl(url: String): Boolean {
    if (url.length > 1024) return false
    val uri = try { java.net.URI(url) } catch (e: Exception) { return false }
    if (uri.scheme != "https" || uri.userInfo != null || uri.query != null ||
        uri.fragment != null || uri.port != -1 && uri.port != 443) return false
    val path = uri.path ?: return false
    if ('%' in path || '\\' in path || path.split('/').any { it == "." || it == ".." }) return false
    return when (uri.host) {
        in JSDELIVR_HOSTS + "testingcf.jsdelivr.net" -> Regex(
            "/gh/15482105zl-wq/(DustGo@mirror/dustgo-\\d+(\\.\\d+){0,5}\\.apk" +
            "|DustSkip@mirror/dustskip\\.apk|DustSpeak@mirror/dustspeak\\.apk" +
            "|DustOra@[0-9a-f]{40}/\\d+(\\.\\d+){0,5}/part-\\d{3}\\.bin" +
            "|DustOra@update-mirror-\\d+/\\d+(\\.\\d+){0,5}/part-\\d{3}\\.bin)").matches(path)
        "raw.githubusercontent.com" -> Regex(
            "/15482105zl-wq/DustGo/mirror/dustgo-\\d+(\\.\\d+){0,5}\\.apk").matches(path)
        "github.com" -> Regex(
            "/15482105zl-wq/(DustGo/releases/download/v\\d+(\\.\\d+){0,5}/DustGo-v\\d+(\\.\\d+){0,5}\\.apk" +
            "|DustOra/releases/download/\\d+(\\.\\d+){0,5}/DustOra-\\d+(\\.\\d+){0,5}-arm64-v8a\\.apk" +
            "|DustSkip/releases/download/v\\d+(\\.\\d+){0,5}/dustskip-v\\d+(\\.\\d+){0,5}\\.apk" +
            "|DustSpeak/releases/download/v\\d+(\\.\\d+){0,5}/DustSpeak-\\d+(\\.\\d+){0,5}\\.apk)")
            .matches(path)
        "api.github.com" -> Regex(
            "/repos/15482105zl-wq/DustGo/releases/assets/\\d+").matches(path)
        else -> false
    }
}

/** Sibling-app install gate: package name match and every signer pinned for this app. */
fun verifyOpenApp(app: OpenApp, archivePkg: String?, certSha256: List<String>): Boolean =
    archivePkg == app.pkg && certSha256.isNotEmpty() &&
        certSha256.all { it.lowercase() in app.certSha256 }

/** Deterministic HTTP failures never succeed on retry (except timeout / rate limit). */
fun isDeterministicHttp(code: Int): Boolean = code in 400..499 && code != 408 && code != 429

/** Progress UI throttle: emit on >=0.5% change, completion, or 500ms elapsed. */
fun shouldEmitProgress(lastFraction: Float, lastMs: Long, fraction: Float, nowMs: Long): Boolean =
    fraction >= 1f || kotlin.math.abs(fraction - lastFraction) >= 0.005f || nowMs - lastMs >= 500

fun sha256Hex(file: File, checkActive: () -> Unit = {}): String {
    val d = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { val buf = ByteArray(1 shl 16)
        while (true) { checkActive(); val n = it.read(buf); if (n < 0) break; d.update(buf, 0, n) } }
    return d.digest().joinToString("") { "%02x".format(it) }
}

/**
 * Validate a 206 Content-Range ("bytes <start>-<end>/<total|*>") against the resume
 * offset we asked for and the expected total size. Missing/mismatched header means the
 * appended bytes cannot be trusted; caller drops the partial and restarts in full.
 */
fun contentRangeOk(header: String?, resumeFrom: Long, expectedSize: Long): Boolean {
    if (header == null) return false
    val m = Regex("""bytes (\d+)-(\d+)/(\d+|\*)""").matchEntire(header.trim()) ?: return false
    val start = m.groupValues[1].toLongOrNull() ?: return false
    val end = m.groupValues[2].toLongOrNull() ?: return false
    if (start != resumeFrom || end < start) return false
    val total = m.groupValues[3].toLongOrNull()
    if (expectedSize > 0) {
        if (total != null && total != expectedSize) return false
        if (end >= expectedSize) return false
    }
    return true
}

/** A cached chunk is reusable only if size and a well-formed hash both match the manifest. */
fun chunkValid(file: File, meta: ChunkMeta, checkActive: () -> Unit = {}): Boolean {
    if (!file.exists() || file.length() == 0L) return false
    if (meta.size <= 0 || file.length() != meta.size) return false
    if (!isSha256Hex(meta.sha256)) return false
    return sha256Hex(file, checkActive).equals(meta.sha256, true)
}

/**
 * Cache dir name, traversal-proof even for a hostile entry that bypassed config
 * validation: the id is reduced to a safe token and the sha part is hex or a
 * hash of the raw value, so the result is always a single plain path segment.
 */
fun cacheDirName(entry: PkgEntry): String {
    val safeId = entry.id.lowercase().takeIf { it.matches(Regex("[a-z0-9][a-z0-9_-]{0,31}")) }
        ?: ("pkg-" + MessageDigest.getInstance("SHA-256")
            .digest(entry.id.toByteArray()).joinToString("") { "%02x".format(it) }.take(8))
    val shaPart = if (isSha256Hex(entry.sha256)) entry.sha256.lowercase().take(12)
        else MessageDigest.getInstance("SHA-256")
            .digest(entry.sha256.toByteArray()).joinToString("") { "%02x".format(it) }.take(12)
    return "$safeId-$shaPart"
}

/**
 * Additional free bytes still needed, by remaining work only: chunks not yet
 * validly held plus the assembled APK bytes not yet on disk. Bytes already
 * held are already reflected in [freeBytes] and are not charged twice.
 */
fun spaceShortfall(entry: PkgEntry, validChunkBytes: Long, freeBytes: Long,
                   assembledHeldBytes: Long = 0): Long {
    val need = (entry.size - validChunkBytes).coerceAtLeast(0) +
        (entry.size - assembledHeldBytes).coerceAtLeast(0)
    return if (freeBytes >= need) 0 else need - freeBytes
}

/** Daily auto update check gate. */
fun shouldAutoCheck(lastCheckMs: Long, snoozeUntilMs: Long, nowMs: Long): Boolean =
    nowMs >= snoozeUntilMs && nowMs - lastCheckMs >= 24L * 60 * 60 * 1000

data class ReleaseInfo(val version: String, val pageUrl: String, val apkUrls: List<String>,
                       val apkSize: Long, val apkSha256: String = "",
                       val fromMirror: Boolean = false)

/**
 * Parse GitHub releases/latest JSON; null (never throws) when anything is off:
 * draft/prerelease, non-formal tag, no asset bound to this version by name
 * (DustGo-v<version>.apk), missing/malformed sha256 digest, or bad size.
 * The second address is kept only when it is a well-formed GitHub API asset
 * url for this repo, and html_url is trusted only when it is exactly this
 * release's page (otherwise the canonical page is substituted).
 */
fun parseRelease(json: String): ReleaseInfo? = try {
    if (!jsonDepthOk(json)) null else {
    val o = JSONObject(json)
    val rawTag = o.optString("tag_name").trim()
    val tag = rawTag.removePrefix("v").trim()
    val assets = o.optJSONArray("assets")
    if (o.optBoolean("draft") || o.optBoolean("prerelease") ||
        !isFormalVersion(tag) || assets == null) null
    else {
        val expectedName = "DustGo-v$tag.apk"
        var found: ReleaseInfo? = null
        for (i in 0 until assets.length()) {
            val a = assets.optJSONObject(i) ?: continue
            val name = a.optString("name")
            if (name != expectedName || isTestAssetName(name)) continue
            val dl = a.optString("browser_download_url")
            if (dl != "https://github.com/15482105zl-wq/DustGo/releases/download/$rawTag/$name") continue
            val size = a.optLong("size")
            val sha = a.optString("digest").removePrefix("sha256:").trim().lowercase()
            if (size <= 0 || size > MAX_APK_SIZE || !isSha256Hex(sha)) continue
            val apiUrl = a.optString("url").trim()
                .takeIf { Regex("""https://api\.github\.com/repos/15482105zl-wq/DustGo/releases/assets/\d+""")
                    .matches(it) }
            val canonicalPage = "https://github.com/15482105zl-wq/DustGo/releases/tag/$rawTag"
            val page = o.optString("html_url").trim().takeIf { it == canonicalPage } ?: canonicalPage
            found = ReleaseInfo(tag, page, listOfNotNull(dl, apiUrl), size, sha)
            break
        }
        found
    }
    }
} catch (e: Exception) { null } catch (e: StackOverflowError) { null }

/**
 * Parse mirror-branch update index ({version,size,sha256,file?}); APK urls span the three
 * jsDelivr hosts + GitHub raw + Release asset. The mirror APK name carries the version
 * (dustgo-<version>.apk) so a stale CDN cache of the previous release can never be served
 * under the new name; old clients ignore the extra index field and keep using dustgo.apk,
 * which CI still updates alongside. Missing size/sha256 rejects the index outright:
 * same-version mirror results outrank the GitHub API, and a hash-less index would
 * silently skip download verification.
 */
fun parseUpdateIndex(json: String): ReleaseInfo? = try {
    if (!jsonDepthOk(json)) null else {
    val o = JSONObject(json)
    val version = o.optString("version").removePrefix("v").trim()
    val size = o.optLong("size")
    val sha = o.optString("sha256").trim().lowercase()
    if (!isFormalVersion(version) || size <= 0 || size > MAX_APK_SIZE || !isSha256Hex(sha)) null
    else {
        // File name is bound to the version; anything else falls back to the bound name.
        val file = o.optString("file").trim()
            .takeIf { it == "dustgo-$version.apk" } ?: "dustgo-$version.apk"
        val urls = expandJsDelivr("https://cdn.jsdelivr.net/gh/15482105zl-wq/DustGo@mirror/$file") +
            listOf("https://raw.githubusercontent.com/15482105zl-wq/DustGo/mirror/$file",
                   "https://github.com/15482105zl-wq/DustGo/releases/download/v$version/DustGo-v$version.apk")
        ReleaseInfo(version, "https://github.com/15482105zl-wq/DustGo/releases/tag/v$version",
            urls, size, sha, fromMirror = true)
    }
    }
} catch (e: Exception) { null } catch (e: StackOverflowError) { null }

/**
 * Highest formal version wins. Same-version results are merged: the primary
 * record prefers a non-mirror (GitHub API) result with a well-formed sha, so a
 * wrong-but-well-formed mirror sha cannot permanently block self-update, while
 * the mirror addresses stay in the list as extra sources (a hash mismatch on
 * one source now falls through to the next). Pre-release versions never win
 * over a formal one (compareVersion ranks them below the same core, and a
 * higher-core pre-release is dropped when any formal result exists).
 */
fun pickLatestRelease(infos: List<ReleaseInfo>): ReleaseInfo? {
    if (infos.isEmpty()) return null
    val formal = infos.filter { isFormalVersion(it.version) }
    val pool = formal.ifEmpty { infos }
    val bestVersion = pool.maxWithOrNull { a, b -> compareVersion(a.version, b.version) }!!.version
    val same = pool.filter { compareVersion(it.version, bestVersion) == 0 }
    val primary = same.sortedWith(
        // A hash-less record must never outrank a verifiable one.
        compareBy<ReleaseInfo> { !isSha256Hex(it.apkSha256) }
            .thenBy { it.fromMirror }
            .thenByDescending { it.apkUrls.size }
    ).first()
    // Merge only addresses that claim the primary hash: urls from a record
    // with a different sha would hash-fail against the primary and waste the
    // fallback, and must never let a wrong-hash record's bytes be trusted.
    val mergedUrls = (primary.apkUrls + same
        .filter { it.apkSha256.equals(primary.apkSha256, true) }
        .flatMap { it.apkUrls }).distinct()
    return if (mergedUrls == primary.apkUrls) primary else primary.copy(apkUrls = mergedUrls)
}

/** Connectivity failure wording by cause. */
fun connectError(kind: String): String = when (kind) {
    "dns" -> "测速不通过（域名解析失败），请确认加速已开启、节点已选好后重试。"
    "timeout" -> "测速不通过（连接超时），请确认加速已开启、节点已选好后重试。"
    "ssl" -> "测速不通过（证书校验失败），请确认加速已开启、节点已选好后重试。"
    else -> "测速不通过，请确认加速已开启、节点已选好后重试。"
}
