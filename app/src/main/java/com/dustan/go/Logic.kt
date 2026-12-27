package com.dustan.go

enum class Status { OK, OUTDATED, MISSING, MISMATCH }

data class ComponentDef(val id: String, val name: String, val pkg: String, val desc: String)
val COMPONENTS = listOf(
    ComponentDef("gsf", "谷歌服务框架", "com.google.android.gsf", "三件套的基础，先装它"),
    ComponentDef("gms", "Play 服务", "com.google.android.gms", "谷歌应用运行靠它，版本太旧容易闪退、登不上"),
    ComponentDef("vending", "Play 商店", "com.android.vending", "下载和更新谷歌应用的地方"),
    ComponentDef("gbox", "华为 Gbox 辅助", "com.gbox.android", "华为手机走 Gbox，不装三件套"),
)

/** API level -> Android release major (12..17; gsf packages verified per-release, minSdk == release API). */
fun androidRelease(sdk: Int): Int = when (sdk) { 31, 32 -> 12; 33 -> 13; 34 -> 14; 35 -> 15; 36 -> 16; 37 -> 17; else -> if (sdk < 31) 11 else 17 }

fun leadingInt(v: String?): Int? = v?.trim()?.takeWhile { it.isDigit() }?.toIntOrNull()

/**
 * Judge one component.
 * gsf: versionName is the Android release it was built for; must equal device release.
 * others: compare dotted version with recommended from config (null = no recommendation known).
 */
fun evaluate(id: String, installedVersion: String?, sdk: Int, recommended: String?): Pair<Status, String> {
    if (installedVersion == null) return Status.MISSING to "没装"
    if (id == "gsf") {
        val built = leadingInt(installedVersion)
        val rel = androidRelease(sdk)
        return if (built != null && built != rel) Status.MISMATCH to "版本与安卓 $rel 不匹配"
        else Status.OK to "已装 · $installedVersion"
    }
    if (recommended != null && compareVersion(installedVersion, recommended) < 0)
        return Status.OUTDATED to "版本偏旧 · $installedVersion，建议更新到 $recommended"
    return Status.OK to "已装 · $installedVersion"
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

fun summary(statuses: List<Status>): String {
    val bad = statuses.count { it != Status.OK }
    return if (bad == 0) "三件套齐全，版本匹配。可以点连通测试确认能不能打开谷歌。"
    else "还差 $bad 项，点下面一步步补齐，装完回来自动复检打勾。"
}

enum class Brand { VIVO, HUAWEI, OTHER }
fun brandOf(manufacturer: String, brand: String): Brand {
    val s = (manufacturer + " " + brand).lowercase()
    return when {
        "vivo" in s || "iqoo" in s -> Brand.VIVO
        "huawei" in s || "honor" in s -> Brand.HUAWEI
        else -> Brand.OTHER
    }
}

/** Free subscription expires on the 1st: remind on the 1st and in the last 3 days of a month. */
fun expiryReminder(dayOfMonth: Int, daysInMonth: Int): String? = when {
    dayOfMonth == 1 -> "今天是 1 号，免费订阅已到期，请回站内重新领取当月链接。"
    dayOfMonth > daysInMonth - 3 -> "免费订阅每月 1 号到期，到期后请回站内重新领取当月链接。"
    else -> null
}

data class PkgEntry(val id: String, val version: String, val size: Long, val sha256: String, val chunks: List<String>, val android: Int?)

/** Minimal parser for our own config/packages.json schema (no external JSON lib). */
fun parseConfig(json: String): List<PkgEntry> {
    val out = mutableListOf<PkgEntry>()
    val objRe = Regex("\\{[^{}]*\"id\"[^{}]*\\}")
    for (m in objRe.findAll(json)) {
        val o = m.value
        fun str(k: String) = Regex("\"$k\"\\s*:\\s*\"([^\"]*)\"").find(o)?.groupValues?.get(1)
        fun num(k: String) = Regex("\"$k\"\\s*:\\s*(\\d+)").find(o)?.groupValues?.get(1)?.toLongOrNull()
        val id = str("id") ?: continue
        val chunks = Regex("\"chunks\"\\s*:\\s*\\[([^]]*)]").find(o)?.groupValues?.get(1)
            ?.let { Regex("\"([^\"]+)\"").findAll(it).map { g -> g.groupValues[1] }.toList() } ?: emptyList()
        out += PkgEntry(id, str("version") ?: "", num("size") ?: 0L, str("sha256") ?: "", chunks, num("android")?.toInt())
    }
    return out
}

/** Pick the package entry for this device: gsf is per-Android-release, others single entry. */
fun pickEntry(entries: List<PkgEntry>, id: String, sdk: Int): PkgEntry? =
    entries.firstOrNull { it.id == id && (it.android == null || it.android == androidRelease(sdk)) }
