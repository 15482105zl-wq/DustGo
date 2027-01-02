package com.dustan.go

import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

class LogicTest {
    private fun info(v: String?, enabled: Boolean = true,
                     certs: List<String> = listOf(PINNED_CERTS["gsf"]!!.first())) =
        InstalledInfo(v, enabled, certs)

    @Test fun missing() = assertEquals(Status.MISSING, evaluate("gms", null, 34, "26.44.32").first)
    @Test fun disabled() {
        val r = evaluate("gms", info("26.44.32", false), 34, "26.44.32")
        assertEquals(Status.DISABLED, r.first); assertTrue(r.second.contains("已停用"))
    }
    @Test fun versionNameEmpty() =
        assertEquals(Status.UNKNOWN, evaluate("gms", info(""), 34, "26.44.32").first)
    @Test fun gsfMatch() = assertEquals(Status.OK, evaluate("gsf", info("14"), 34, null).first)
    @Test fun gsfMismatch() = assertEquals(Status.MISMATCH, evaluate("gsf", info("12"), 34, null).first)
    @Test fun gsfUnparsable() =
        assertEquals(Status.UNKNOWN, evaluate("gsf", info("beta"), 34, null).first)
    @Test fun gsfRealVersionStrings() {
        assertEquals(Status.OK, evaluate("gsf", info("14-13361510"), 34, null).first)
        assertEquals(Status.OK, evaluate("gsf", info("16-14848146"), 36, null).first)
    }
    @Test fun gmsOutdated() = assertEquals(Status.OUTDATED, evaluate("gms", info("24.01.1"), 34, "26.44.32").first)
    @Test fun gmsOk() = assertEquals(Status.OK, evaluate("gms", info("26.44.32"), 34, "26.44.32").first)
    @Test fun noRecommendedNotOk() {
        val r = evaluate("gms", info("20.0.0"), 34, null)
        assertEquals(Status.UNVERIFIED, r.first); assertTrue(r.second.contains("暂时无法比对版本"))
    }
    @Test fun releaseMap() {
        assertEquals(12, androidRelease(31)); assertEquals(12, androidRelease(32))
        assertEquals(14, androidRelease(34)); assertEquals(16, androidRelease(36))
        assertEquals(17, androidRelease(37)); assertEquals(0, androidRelease(38))
    }
    @Test fun gsfNoWrongReleaseFallback() {
        val e = listOf(PkgEntry("gsf", "14", 1, "ab", listOf(ChunkMeta(1, "", listOf("https://a/1"))), 14))
        assertNull(pickEntry(e, "gsf", 35))
    }
    @Test fun gsfEntryMustCarryAndroid() {
        val e = listOf(PkgEntry("gsf", "14", 1, "ab", listOf(ChunkMeta(1, "", listOf("https://a/1"))), null))
        assertNull(pickEntry(e, "gsf", 34))
    }
    @Test fun configV2() {
        val j = """{"packages":[{"id":"gsf","android":14,"version":"14","size":123,"sha256":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            "chunks":[{"size":100,"sha256":"aa","urls":["https://a/1","https://b/1"]},
                      {"size":23,"sha256":"bb","urls":["https://a/2"]}]},
            {"id":"gms","version":"26.44.32","size":9,"sha256":"cd","chunks":["https://b/1"]}]}"""
        val e = parseConfig(j); assertEquals(2, e.size); assertEquals(2, e[0].chunks.size)
        assertEquals(2, e[0].chunks[0].urls.size); assertEquals(100L, e[0].chunks[0].size)
        assertEquals("14", pickEntry(e, "gsf", 34)?.version)
    }
    @Test fun configEmptyAndMissingFields() {
        assertTrue(parseConfig("{}").isEmpty())
        assertTrue(parseConfig("""{"packages":[]}""").isEmpty())
        val e = parseConfig("""{"packages":[{"version":"1"},{"id":"gms"}]}""")
        assertEquals(1, e.size); assertTrue(e[0].chunks.isEmpty())
    }
    @Test fun repoConfigGsfSixVersions() {
        var dir: File? = File(System.getProperty("user.dir"))
        var cfg: File? = null
        while (dir != null && cfg == null) {
            val c = File(dir, "config/packages.json"); if (c.exists()) cfg = c
            val c2 = File(dir, "../config/packages.json"); if (cfg == null && c2.exists()) cfg = c2
            dir = dir.parentFile
        }
        assertNotNull("config/packages.json not found", cfg)
        val entries = parseConfig(cfg!!.readText())
        val gsf = entries.filter { it.id == "gsf" }
        assertEquals(listOf(12, 13, 14, 15, 16, 17), gsf.mapNotNull { it.android }.sorted())
        assertTrue(entries.all { it.chunks.isNotEmpty() &&
            it.chunks.all { c -> c.urls.size >= 4 && c.sha256.isNotEmpty() } })
        assertTrue("repo config must pass strict validation", isValidConfig(entries))
        assertTrue(entries.all { e -> e.chunks.all { c ->
            JSDELIVR_HOSTS.all { h -> c.urls.any { it.contains(h) } } } })
    }
    @Test fun chunkValidationBadAndTruncated() {
        val dir = Files.createTempDirectory("dustgo-test").toFile()
        val f = File(dir, "part0"); f.writeBytes(byteArrayOf(1, 2, 3, 4))
        val meta = ChunkMeta(4, sha256Hex(f), listOf("https://a/1"))
        assertTrue(chunkValid(f, meta))
        f.writeBytes(byteArrayOf(1, 2, 3))
        assertFalse(chunkValid(f, meta))
        f.writeBytes(byteArrayOf(9, 9, 9, 9))
        assertFalse(chunkValid(f, meta))
        dir.deleteRecursively()
    }
    @Test fun cacheDirVersioned() {
        val a = PkgEntry("gms", "1", 1, "abcdef012345"+"0".repeat(52), emptyList(), null)
        val b = PkgEntry("gms", "2", 1, "0123456789ab"+"0".repeat(52), emptyList(), null)
        assertNotEquals(cacheDirName(a), cacheDirName(b))
        assertEquals("gms-abcdef012345", cacheDirName(a))
    }
    @Test fun spaceCheck() {
        val e = PkgEntry("gms", "1", 1000, "ab", emptyList(), null)
        assertEquals(0L, spaceShortfall(e, 0, 2000))
        assertEquals(500L, spaceShortfall(e, 0, 1500))
        assertEquals(0L, spaceShortfall(e, 1000, 1000))
    }
    @Test fun certPinning() {
        val google = PINNED_CERTS["gms"]!!.first()
        assertTrue(verifyPackage("gms", "com.google.android.gms", listOf(google)))
        assertFalse(verifyPackage("gms", "com.evil.fake", listOf(google)))
        assertFalse(verifyPackage("gms", "com.google.android.gms", listOf("00".repeat(32))))
        assertFalse(verifyPackage("gms", "com.google.android.gms", emptyList()))
        assertTrue(verifyPackage("gbox", "com.gbox.android", listOf(PINNED_CERTS["gbox"]!!.first())))
    }
    @Test fun selfUpdateGate() {
        val own = listOf("aa".repeat(32)); val other = listOf("bb".repeat(32))
        val ancestor = listOf("cc".repeat(32))
        assertTrue(verifySelfUpdate("com.dustan.go", own, emptyList(), own))
        // Rotated forward from us: our current key is in the archive lineage.
        assertTrue(verifySelfUpdate("com.dustan.go", other, own + other, own))
        // Shared ancestor only, or signed with an older key from our history: no.
        assertFalse(verifySelfUpdate("com.dustan.go", other, ancestor + other, own))
        assertFalse(verifySelfUpdate("com.dustan.go", ancestor, ancestor, own))
        assertFalse(verifySelfUpdate("com.dustan.go", other, emptyList(), own))
        assertFalse(verifySelfUpdate("com.evil.go", own, emptyList(), own))
        // Multi-signer superset [own, evil] never passes.
        assertFalse(verifySelfUpdate("com.dustan.go", own + other, own + other, own))
    }
    @Test fun releaseParse() {
        val j = """{"tag_name":"v1.0.1","html_url":"https://github.com/15482105zl-wq/DustGo/releases/tag/v1.0.1",
            "assets":[{"name":"DustGo-v1.0.1.apk","size":123,"browser_download_url":"https://github.com/15482105zl-wq/DustGo/releases/download/v1.0.1/DustGo-v1.0.1.apk","digest":"sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
                        "url":"https://api.github.com/repos/15482105zl-wq/DustGo/releases/assets/1"}]}"""
        val r = parseRelease(j)!!
        assertEquals("1.0.1", r.version); assertEquals(2, r.apkUrls.size); assertEquals(123L, r.apkSize); assertEquals("b".repeat(64), r.apkSha256)
        assertNull(parseRelease("""{"assets":[]}"""))
        assertNull(parseRelease("""{"tag_name":"v1.0.1","assets":[]}"""))
    }
    @Test fun autoCheckDaily() {
        val day = 24L * 60 * 60 * 1000
        assertTrue(shouldAutoCheck(0, 0, day))
        assertFalse(shouldAutoCheck(day, 0, day + 1000))
        assertTrue(shouldAutoCheck(0, 0, 2 * day))
    }
    @Test fun connectErrorWording() {
        assertTrue(connectError("dns").contains("域名解析"))
        assertTrue(connectError("timeout").contains("超时"))
        assertTrue(connectError("ssl").contains("证书"))
    }

    // ---- 1.0.2 review items 1,2,4,6 + suggestions ----
    @Test fun updateActionKnownWithoutUrlsFetchesFirst() {
        val known = ReleaseInfo("1.0.2", "", emptyList(), 0)
        assertEquals(UpdateAction.FETCH_THEN_DOWNLOAD, updateAction(known, "1.0.1"))
        val fresh = ReleaseInfo("1.0.2", "", listOf("https://github.com/dl"), 123)
        assertEquals(UpdateAction.DOWNLOAD, updateAction(fresh, "1.0.1"))
        assertEquals(UpdateAction.NONE, updateAction(fresh, "1.0.2"))
        assertEquals(UpdateAction.NONE, updateAction(null, "1.0.1"))
    }
    @Test fun knownUpdateDialogOnLaunch() {
        assertTrue(shouldShowKnownUpdateDialog("1.0.2", "1.0.1", ""))
        assertTrue(shouldShowKnownUpdateDialog("1.0.2", "1.0.1", "1.0.1"))
        assertFalse(shouldShowKnownUpdateDialog("1.0.2", "1.0.1", "1.0.2"))
        assertFalse(shouldShowKnownUpdateDialog("1.0.1", "1.0.1", ""))
        assertFalse(shouldShowKnownUpdateDialog("", "1.0.1", ""))
        assertFalse(shouldShowKnownUpdateDialog(null, "1.0.1", ""))
    }
    @Test fun generationGuardInvalidatesOldTask() {
        val g = GenerationGuard()
        val first = g.next(); assertTrue(g.isCurrent(first))
        val second = g.next()
        assertFalse(g.isCurrent(first)); assertTrue(g.isCurrent(second))
    }
    @Test fun downloadButtonVisibility() {
        assertTrue(shouldShowDownload(Status.MISSING))
        assertTrue(shouldShowDownload(Status.OUTDATED))
        assertTrue(shouldShowDownload(Status.MISMATCH))
        assertFalse(shouldShowDownload(Status.UNVERIFIED))
        assertFalse(shouldShowDownload(Status.DISABLED))
        assertFalse(shouldShowDownload(Status.OK))
    }
    @Test fun preferredSourceOrderingAndHttps() {
        val urls = listOf("https://cdn.jsdelivr.net/a", "https://raw.githubusercontent.com/a",
            "http://evil.example/a")
        assertEquals(listOf("https://raw.githubusercontent.com/a", "https://cdn.jsdelivr.net/a"),
            orderUrls(urls, "raw.githubusercontent.com"))
        assertEquals(listOf("https://cdn.jsdelivr.net/a", "https://raw.githubusercontent.com/a"),
            orderUrls(urls, null))
        assertEquals(2, httpsOnly(urls).size)
    }
    @Test fun validConfigGate() {
        fun e(id: String) = PkgEntry(id, "1", 1, "a".repeat(64),
            listOf(ChunkMeta(1, "b".repeat(64), listOf("https://cdn.jsdelivr.net/gh/15482105zl-wq/DustGo@packages/x/part000"))), if (id=="gsf") 14 else null)
        assertTrue(isValidConfig(listOf(e("gsf"), e("gms"), e("vending"))))
        assertFalse(isValidConfig(emptyList()))
        assertFalse(isValidConfig(listOf(e("gsf"))))
        assertFalse(isValidConfig(listOf(e("gsf"), e("gms"),
            PkgEntry("vending", "1", 1, "a".repeat(64), emptyList(), null))))
    }
    @Test fun playProbeOnlyMeasured204() {
        assertTrue(playProbeOk(204))
        assertFalse(playProbeOk(200)); assertFalse(playProbeOk(403)); assertFalse(playProbeOk(451))
    }

    // ---- 1.0.3 review items A,B,D,F ----
    @Test fun serialGateOneWriterAcrossCancelRestart() = runBlocking {
        val gate = SerialGate()
        val active = AtomicInteger(0); val maxActive = AtomicInteger(0)
        val completed = mutableListOf<Int>()
        fun start(n: Int) = launch {
            gate.run {
                val now = active.incrementAndGet()
                maxActive.accumulateAndGet(now) { a, b -> maxOf(a, b) }
                try { delay(300); synchronized(completed) { completed += n } }
                finally { active.decrementAndGet() }
            }
        }
        val j1 = start(1); delay(50)
        val j2 = start(2); delay(50)
        j1.cancel(); val j3 = start(3); j2.cancel()
        j3.join(); j1.join(); j2.join()
        assertEquals(1, maxActive.get())
        assertEquals(listOf(3), completed)
    }
    @Test fun snoozeQuietsAutoDialogThisLaunchOnly() {
        assertTrue(shouldShowUpdateDialog(auto = true, dismissedThisVersion = false, snoozedThisLaunch = false))
        assertFalse(shouldShowUpdateDialog(auto = true, dismissedThisVersion = false, snoozedThisLaunch = true))
        assertFalse(shouldShowUpdateDialog(auto = true, dismissedThisVersion = true, snoozedThisLaunch = false))
        assertTrue(shouldShowUpdateDialog(auto = false, dismissedThisVersion = true, snoozedThisLaunch = true))
    }
    @Test fun validConfigStrictHashAndSize() {
        fun e(id: String, size: Long = 10, sha: String = "a".repeat(64),
              chunk: ChunkMeta = ChunkMeta(10, "b".repeat(64), listOf("https://cdn.jsdelivr.net/gh/15482105zl-wq/DustGo@packages/x/part000"))) =
            PkgEntry(id, "1", size, sha, listOf(chunk), if (id=="gsf") 14 else null)
        val good = listOf(e("gsf"), e("gms"), e("vending"))
        assertTrue(isValidConfig(good))
        assertFalse(isValidConfig(listOf(e("gsf", sha = ""), e("gms"), e("vending"))))
        assertFalse(isValidConfig(listOf(e("gsf", size = 0), e("gms"), e("vending"))))
        assertFalse(isValidConfig(listOf(e("gsf"), e("gms", chunk = ChunkMeta(10, "", listOf("https://cdn.jsdelivr.net/gh/15482105zl-wq/DustGo@packages/x/part000"))), e("vending"))))
        assertFalse(isValidConfig(listOf(e("gsf"), e("gms"), e("vending", chunk = ChunkMeta(0, "b".repeat(64), listOf("https://cdn.jsdelivr.net/gh/15482105zl-wq/DustGo@packages/x/part000"))))))
    }
    @Test fun jsDelivrThreeHostsAndUpdateIndex() {
        val urls = expandJsDelivr("https://cdn.jsdelivr.net/gh/15482105zl-wq/DustGo@packages/x/part000")
        assertEquals(JSDELIVR_HOSTS.map { "https://$it/gh/15482105zl-wq/DustGo@packages/x/part000" }, urls)
        assertEquals(4, CONFIG_URLS.size); assertEquals(4, UPDATE_INDEX_URLS.size)
        val info = parseUpdateIndex("""{"version":"1.0.3","size":123,"sha256":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}""")!!
        assertEquals("1.0.3", info.version); assertEquals(123L, info.apkSize); assertEquals("a".repeat(64), info.apkSha256)
        assertEquals(5, info.apkUrls.size)
        assertTrue(JSDELIVR_HOSTS.all { h -> info.apkUrls.any { it.contains(h) } })
        // versioned mirror name, no stale-cache dustgo.apk for new clients
        assertTrue(info.apkUrls.take(4).all { it.endsWith("/dustgo-1.0.3.apk") })
        assertNull(parseUpdateIndex("""{"size":1}"""))
        // missing/zero size or blank sha256: index rejected, never skips hash check
        assertNull(parseUpdateIndex("""{"version":"1.0.4","sha256":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}"""))
        assertNull(parseUpdateIndex("""{"version":"1.0.4","size":0,"sha256":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}"""))
        assertNull(parseUpdateIndex("""{"version":"1.0.4","size":10}"""))
        assertNull(parseUpdateIndex("""{"version":"1.0.4","size":10,"sha256":"  "}"""))
        // explicit file field honoured, junk file field falls back to versioned name
        val named = parseUpdateIndex(
            """{"version":"1.0.4","size":10,"sha256":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","file":"dustgo-1.0.4.apk"}""")!!
        assertTrue(named.apkUrls.take(4).all { it.endsWith("/dustgo-1.0.4.apk") })
        val junk = parseUpdateIndex(
            """{"version":"1.0.4","size":10,"sha256":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","file":"../evil.apk"}""")!!
        assertTrue(junk.apkUrls.take(4).all { it.endsWith("/dustgo-1.0.4.apk") })
    }
    @Test fun pickLatestReleaseHighestVersionThenMostUrls() {
        val a = ReleaseInfo("1.0.3", "", listOf("u1"), 1)
        val b = ReleaseInfo("1.0.4", "", listOf("u1"), 1)
        val c = ReleaseInfo("1.0.4", "", listOf("u1", "u2"), 1)
        assertEquals(c, pickLatestRelease(listOf(a, b, c)))
        assertEquals(a, pickLatestRelease(listOf(a)))
        assertNull(pickLatestRelease(emptyList()))
    }
    @Test fun huaweiDialogComponents() {
        // dialog order: GBox first, GSpace backup; both carry pinned cert + expected pkg
        assertEquals(listOf("gbox", "gspace"), HUAWEI_COMPONENTS.map { it.id })
        assertEquals(listOf("com.gbox.android", "com.gspace.android"), HUAWEI_COMPONENTS.map { it.pkg })
        HUAWEI_COMPONENTS.forEach {
            assertTrue(PINNED_CERTS[it.id]!!.isNotEmpty())
            assertEquals(it.pkg, EXPECTED_PKG[it.id])
        }
        // home cards stay the three core components
        assertEquals(listOf("gsf", "gms", "vending"), COMPONENTS.take(3).map { it.id })
    }
    @Test fun huaweiInstalledStates() {
        assertEquals(Status.MISSING, evaluate("gbox", null, 34, "1.8.5.04").first)
        assertEquals(Status.OK, evaluate("gbox", info("1.8.4.02", certs = listOf(PINNED_CERTS["gbox"]!!.first())), 34, "1.8.5.04").first)
        assertEquals(Status.MISSING, evaluate("gspace", null, 34, "2.3.3").first)
        assertEquals(Status.OUTDATED, evaluate("gspace", info("2.3.2"), 34, "2.3.3").first)
        assertEquals(Status.OK, evaluate("gspace", info("2.3.3", certs = listOf(PINNED_CERTS["gspace"]!!.first())), 34, "2.3.3").first)
        assertTrue(shouldShowDownload(Status.MISSING)); assertTrue(shouldShowDownload(Status.OUTDATED))
        assertFalse(shouldShowDownload(Status.OK))
    }
    @Test fun updateIndexHyphenPrereleaseFile() {
        // Prerelease versions never enter the self-update channel.
        assertNull(parseUpdateIndex(
            """{"version":"1.0.6-beta.1","size":10,"sha256":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","file":"dustgo-1.0.6-beta.1.apk"}"""))
    }
    @Test fun redirectStaysHttps() {
        assertEquals("https://b.example/x", redirectTarget("https://a.example/y", "https://b.example/x"))
        assertEquals("https://a.example/z", redirectTarget("https://a.example/y", "/z"))
        assertNull(redirectTarget("https://a.example/y", "http://b.example/x"))
        assertNull(redirectTarget("https://a.example/y", null))
        assertNull(redirectTarget("https://a.example/y", "  "))
    }

    @Test fun connTrackerCloseDisconnectsAllOnce() {
        val gone = mutableListOf<String>()
        val tracker = ConnTracker<String> { gone.add(it) }
        assertTrue(tracker.register("a")); assertTrue(tracker.register("b"))
        tracker.closeAndDisconnectAll()
        assertEquals(listOf("a", "b"), gone.sorted())
        tracker.closeAndDisconnectAll() // idempotent, no double disconnect
        assertEquals(2, gone.size)
    }

    @Test fun connTrackerRegisterAfterCloseDisconnectsImmediately() {
        val gone = mutableListOf<String>()
        val tracker = ConnTracker<String> { gone.add(it) }
        tracker.closeAndDisconnectAll()
        // Late registration (the old onConn race) must not slip past the sweep.
        assertFalse(tracker.register("late"))
        assertEquals(listOf("late"), gone)
    }

    @Test fun redirectCodesNarrowed() {
        listOf(301, 302, 303, 307, 308).forEach { assertTrue(isRedirectCode(it)) }
        listOf(200, 300, 304, 305, 306, 400).forEach { assertFalse(isRedirectCode(it)) }
    }

    @Test fun openAppsLatestReleaseAndArm64Note() {
        assertEquals(listOf("DustOra", "DustSkip", "DustSpeak"), OPEN_APPS.map { it.name })
        OPEN_APPS.forEach { app ->
            assertTrue(app.downloadUrl.contains("/releases/download/"))
            assertTrue(app.downloadUrl.endsWith(".apk"))
            assertTrue(app.sourceUrl.startsWith("https://github.com/15482105zl-wq/"))
            assertFalse(app.desc.contains("2.0.67"))
            assertFalse(app.desc.contains("1.7.45"))
            assertFalse(app.desc.contains("1.0.22"))
            assertFalse(app.desc.contains("测试中"))
        }
        assertEquals("本地 AI 输入法：九键、14 键、26 键，离线语音、手写、整句联想，模型按需下载。安卓 9.0+。开源免费", OPEN_APPS[0].desc)
        assertEquals("跳广告、通知朗读、Dust岛、来电免打扰、运营商静默（部分品牌）安卓8.0+；跳广告无障碍，来电、运营商需Shizuku，运营商需安卓13+。开源免费", OPEN_APPS[1].desc)
        assertEquals("通知朗读：来通知就念，只念勾选的应用，忙时不用看手机；记录只存本机。安卓 8.0+，需通知读取权限；与 DustSkip 朗读二选一。开源免费", OPEN_APPS[2].desc)
        assertTrue(OPEN_APPS[1].desc.contains("运营商静默"))
        assertTrue(OPEN_APPS[1].desc.contains("Dust岛"))
        // DustSkip is five functions now, Dust island counted in, not an extra.
        assertFalse(OPEN_APPS.any { it.name == "DustGo" })
        listOf("跳广告", "通知朗读", "来电免打扰", "运营商静默", "Dust岛")
            .forEach { assertTrue(OPEN_APPS[1].desc.contains(it)) }
        assertFalse(OPEN_APPS[1].desc.contains("四项"))
        assertFalse(OPEN_APPS[1].desc.contains("外加"))
        // Pinned fallbacks refreshed to current formal releases.
        assertEquals("2.0.67", OPEN_APPS[0].version)
        assertEquals(87542284L, OPEN_APPS[0].size)
        assertEquals("e0ea7b61fb630ffaf9390b2de5a603208021194ab1618441bee591c354d3bbcf", OPEN_APPS[0].sha256)
        assertTrue(OPEN_APPS[1].downloadUrl.contains("/v1.7.45/"))
        assertEquals("1.7.45", OPEN_APPS[1].version)
        assertEquals(5458454L, OPEN_APPS[1].size)
        assertEquals("91af557bc65765263858cf557a6f36e14f84ba59c63354279f0d2fac6c6d6310", OPEN_APPS[1].sha256)
        assertEquals(listOf("com.dustan.dustora", "com.dustan.skipread", "com.dustan.speak"), OPEN_APPS.map { it.pkg })
        OPEN_APPS.forEach { assertTrue(it.size > 0) }
        OPEN_APPS.forEach { app ->
            assertTrue(app.sha256.matches(Regex("[0-9a-f]{64}")))
            assertTrue(app.certSha256.isNotEmpty())
            assertTrue(app.certSha256.all { it.matches(Regex("[0-9a-f]{64}")) })
            assertTrue(verifyOpenApp(app, app.pkg, app.certSha256.toList()))
            assertFalse(verifyOpenApp(app, app.pkg, listOf("0".repeat(64))))
            assertFalse(verifyOpenApp(app, "com.example.fake", app.certSha256.toList()))
        }
        assertEquals("arm64-v8a", OPEN_APPS[0].abi)
        // DustSpeak pinned fallback matches its formal release asset.
        assertEquals("1.0.22", OPEN_APPS[2].version)
        assertEquals(6710531L, OPEN_APPS[2].size)
        assertEquals("aa1cda3042b53aa1c0866f491d0f9370af50bc4f2cfb388bd0f476d72d905cfa",
            OPEN_APPS[2].sha256)
        assertTrue(OPEN_APPS[2].desc.contains("只念勾选的应用"))
    }

    @Test fun openAppDownloadStatesMatchDustSkip() {
        // Button labels: resolving / percent / install / idle.
        assertEquals("正在查找下载…", openAppDownloadLabel(true, 0f, false))
        assertEquals("正在下载 45%", openAppDownloadLabel(true, 0.45f, false))
        assertEquals("正在下载 100%", openAppDownloadLabel(true, 1.5f, false))
        assertEquals("安装", openAppDownloadLabel(false, 0f, true))
        assertEquals("下载安装包", openAppDownloadLabel(false, 0f, false))
        // Card bottom-left: pinned fallback and resolved builds both show
        // version and size.
        assertEquals("v2.0.67 · 87.5 MB", openAppVersionSize(OPEN_APPS[0].version, OPEN_APPS[0].size))
        assertEquals("v1.7.45 · 5.5 MB", openAppVersionSize(OPEN_APPS[1].version, OPEN_APPS[1].size))
        assertEquals("v1.0.22 · 6.7 MB", openAppVersionSize(OPEN_APPS[2].version, OPEN_APPS[2].size))
        assertEquals("v9.9.9 · 777 KB", openAppVersionSize("9.9.9", 777_000L))
        // Card title: name + version/size, pinned fallback included.
        assertEquals("DustOra v2.0.67 · 87.5 MB",
            openAppTitle(OPEN_APPS[0].name, OPEN_APPS[0].version, OPEN_APPS[0].size))
        assertEquals("DustSkip v1.7.45 · 5.5 MB",
            openAppTitle(OPEN_APPS[1].name, OPEN_APPS[1].version, OPEN_APPS[1].size))
        assertEquals("DustSpeak v1.0.22 · 6.7 MB",
            openAppTitle(OPEN_APPS[2].name, OPEN_APPS[2].version, OPEN_APPS[2].size))
        // One download at a time: another busy app blocks starting.
        assertTrue(canStartOpenAppDownload("dustskip", emptySet()))
        assertFalse(canStartOpenAppDownload("dustskip", setOf("dustora")))
        assertFalse(canStartOpenAppDownload("dustspeak", setOf("dustora", "dustskip")))
        // Failure opens the release page of that app.
        assertEquals("https://github.com/15482105zl-wq/DustSpeak/releases/latest",
            openAppReleasePageUrl(OPEN_APPS[2]))
        // Dynamic latest resolves for DustSpeak assets too.
        val speak = OPEN_APPS[2]
        val sha = "b".repeat(64)
        val json = """{"tag_name":"v1.0.99","draft":false,"prerelease":false,"assets":[
            {"name":"DustSpeak-1.0.99.apk","size":777,"digest":"sha256:$sha",
             "browser_download_url":"https://github.com/15482105zl-wq/DustSpeak/releases/download/v1.0.99/DustSpeak-1.0.99.apk"}]}"""
        val resolved = parseOpenAppLatest(speak, json)!!
        assertEquals("1.0.99", resolved.version)
        assertEquals(777L, resolved.size)
        assertTrue(isAllowedDownloadUrl(resolved.downloadUrl))
        assertFalse(isAllowedDownloadUrl(
            "https://github.com/15482105zl-wq/DustSpeak/releases/download/v1.0.99/Other-1.0.99.apk"))
    }


    @Test fun openAppMirrorFirstAndFallback() {
        val sha = "c".repeat(64)
        // Mirror index urls: jsDelivr hosts first, raw last.
        val skip = OPEN_APPS[1]
        val idx = openAppMirrorIndexUrls(skip)
        assertTrue(idx.first().contains("jsdelivr.net/gh/15482105zl-wq/DustSkip@main/update/index.json"))
        assertTrue(idx.last().startsWith("https://raw.githubusercontent.com/"))
        assertTrue(openAppMirrorIndexUrls(OPEN_APPS[0]).first().endsWith("update/latest.json"))
        // Skip index parse: mirror urls before GitHub.
        val skipJson = """{"versionName":"1.7.99","fileSize":123,"sha256":"$sha",
            "downloadUrl":"https://github.com/15482105zl-wq/DustSkip/releases/download/v1.7.99/dustskip-v1.7.99.apk",
            "mirrorDownloadUrl":"https://cdn.jsdelivr.net/gh/15482105zl-wq/DustSkip@mirror/dustskip.apk"}"""
        val sm = parseOpenAppMirrorIndex(skip, skipJson)!!
        assertEquals("1.7.99", sm.version)
        val urls = openAppDownloadUrls(sm)
        assertTrue(urls.first().contains("jsdelivr.net"))
        assertTrue(urls.last().startsWith("https://github.com/"))
        urls.forEach { assertTrue(isAllowedDownloadUrl(it)) }
        // Wrong mirror host / older version / bad hash: rejected.
        assertNull(parseOpenAppMirrorIndex(skip,
            skipJson.replace("cdn.jsdelivr.net", "evil.example.com")))
        assertNull(parseOpenAppMirrorIndex(skip,
            skipJson.replace("1.7.99", "1.7.20")))
        assertNull(parseOpenAppMirrorIndex(skip, skipJson.replace(sha, "xyz")))
        // DustOra chunked mirror parse + chunk urls allowed.
        val ora = OPEN_APPS[0]
        val ref = "d".repeat(40)
        val oraJson = """{"version":"2.0.99","assets":[{"name":"DustOra-2.0.99-arm64-v8a.apk",
            "size":100,"sha256":"$sha","mirror":{"chunkSize":60,"chunks":[
            {"name":"2.0.99/part-000.bin","size":60,"sha256":"$sha","ref":"$ref"},
            {"name":"2.0.99/part-001.bin","size":40,"sha256":"$sha","ref":"$ref"}]}}]}"""
        val om = parseOpenAppMirrorIndex(ora, oraJson)!!
        assertEquals(2, om.mirrorChunks.size)
        openAppChunkUrls(om.mirrorChunks[0]).forEach { assertTrue(isAllowedDownloadUrl(it)) }
        // Chunk sum mismatch: mirror dropped, GitHub asset still resolves.
        val badChunks = parseOpenAppMirrorIndex(ora,
            oraJson.replace("\"size\":40", "\"size\":41"))!!
        assertTrue(badChunks.mirrorChunks.isEmpty())
        // Pinned fallback chunks cover the whole pinned APK by branch name.
        val pinned = openAppPinnedChunks(ora)
        assertEquals(ora.size, pinned.sumOf { it.size })
        assertTrue(pinned.first().ref.startsWith("update-mirror-"))
        // Newest wins; mirror wins ties.
        assertEquals("1.7.99", pickOpenAppResolved(sm, skip)!!.version)
        assertEquals(sm, pickOpenAppResolved(sm, sm.copy(mirrorUrls = emptyList())))
        assertNull(pickOpenAppResolved(null, null))
        // Speak mirror file urls allowed, GitHub last.
        val speakUrls = openAppDownloadUrls(OPEN_APPS[2])
        assertTrue(speakUrls.first().contains("DustSpeak@mirror/dustspeak.apk"))
        speakUrls.forEach { assertTrue(isAllowedDownloadUrl(it)) }
    }

    @Test fun feedbackUrlIsMutualAidForum() {
        assertEquals("https://dustan.lovable.app/vip?forum=1", FEEDBACK_URL)
        // 关于页最上面：问题反馈行必须排在版本行与开源项目卡之前。
        val src = listOf(
            java.io.File("src/main/java/com/dustan/go/MainActivity.kt"),
            java.io.File("app/src/main/java/com/dustan/go/MainActivity.kt"),
        ).firstOrNull { it.isFile }?.readText()
        if (src != null) {
            val about = src.substring(src.indexOf("@Composable fun About"))
            val feedback = about.indexOf("ListRow(\"问题反馈\"")
            val version = about.indexOf("版本 ${'$'}{BuildConfig.VERSION_NAME}")
            val openCard = about.indexOf("Text(\"开源项目\"")
            assertTrue(feedback in 0 until version)
            assertTrue(feedback < openCard)
            assertEquals(feedback, about.lastIndexOf("ListRow(\"问题反馈\""))
        }
    }

    @Test fun cleanupOpenAppCacheNeverDeletesInUseSibling() {
        val dir = Files.createTempDirectory("openapps").toFile()
        try {
            val now = System.currentTimeMillis()
            val stale = now - 8L * 24 * 3600 * 1000
            fun mk(name: String, mtime: Long) = java.io.File(dir, name).apply {
                writeText("x"); setLastModified(mtime) }
            val keep = mk("dustora.apk", stale)               // keep target: never deleted
            val siblingTmp = mk("dustskip.apk.tmp", now)      // being written: fresh
            val siblingReady = mk("dustskip.apk", stale)      // ready to install, protected
            val stray = mk("oldapp.apk", stale)               // expired, unprotected: dropped
            cleanupOpenAppCache(dir, keep, { setOf("dustskip.apk", "dustskip.apk.tmp") }, now)
            assertTrue(keep.exists())
            assertTrue(siblingTmp.exists())
            assertTrue(siblingReady.exists())
            assertFalse(stray.exists())
        } finally { dir.deleteRecursively() }
    }

    @Test fun contentRangeValidation() {
        assertTrue(contentRangeOk("bytes 100-999/1000", 100, 1000))
        assertTrue(contentRangeOk("bytes 100-999/*", 100, 0))
        assertFalse(contentRangeOk(null, 100, 1000))
        assertFalse(contentRangeOk("bytes 0-999/1000", 100, 1000))
        assertFalse(contentRangeOk("bytes 100-999/2000", 100, 1000))
        assertFalse(contentRangeOk("bytes 100-1000/1000", 100, 1000))
        assertFalse(contentRangeOk("garbage", 100, 1000))
    }

    @Test fun deterministicHttpAndProgressThrottle() {
        listOf(400, 403, 404, 410).forEach { assertTrue(isDeterministicHttp(it)) }
        listOf(200, 206, 408, 429, 500, 503).forEach { assertFalse(isDeterministicHttp(it)) }
        assertTrue(shouldEmitProgress(-1f, 0, 0.001f, 100))
        assertFalse(shouldEmitProgress(0.5f, 1000, 0.501f, 1100))
        assertTrue(shouldEmitProgress(0.5f, 1000, 0.501f, 1600))
        assertTrue(shouldEmitProgress(0.99f, 1000, 1f, 1100))
    }

    @Test fun openAppLatestResolvesDynamically() {
        val skip = OPEN_APPS[1]
        assertEquals("https://api.github.com/repos/15482105zl-wq/DustSkip/releases/latest",
            openAppLatestApiUrl(skip))
        val sha = "a".repeat(64)
        val json = """{"tag_name":"v1.7.99","draft":false,"prerelease":false,"assets":[
            {"name":"dustskip-v1.7.99.apk","size":12345,"digest":"sha256:$sha",
             "browser_download_url":"https://github.com/15482105zl-wq/DustSkip/releases/download/v1.7.99/dustskip-v1.7.99.apk"}]}"""
        val r = parseOpenAppLatest(skip, json)!!
        assertEquals("1.7.99", r.version); assertEquals(12345L, r.size); assertEquals(sha, r.sha256)
        assertTrue(r.downloadUrl.endsWith("dustskip-v1.7.99.apk"))
        assertEquals(skip.certSha256, r.certSha256) // signer stays pinned
        // Older tag, prerelease, missing digest, non-github url: all fall back (null).
        assertEquals(null, parseOpenAppLatest(skip, json.replace("v1.7.99", "v1.7.20")))
        assertEquals(null, parseOpenAppLatest(skip, json.replace("\"prerelease\":false", "\"prerelease\":true")))
        assertEquals(null, parseOpenAppLatest(skip, json.replace("sha256:$sha", "")))
        assertEquals(null, parseOpenAppLatest(skip, json.replace("https://github.com/", "https://example.com/")))
        // ABI-pinned app only takes the matching asset.
        val ora = OPEN_APPS[0]
        val oraJson = """{"tag_name":"2.0.99","assets":[
            {"name":"DustOra-2.0.99-x86_64.apk","size":1,"digest":"sha256:$sha",
             "browser_download_url":"https://github.com/15482105zl-wq/DustOra/releases/download/2.0.99/x.apk"},
            {"name":"DustOra-2.0.99-arm64-v8a.apk","size":2,"digest":"sha256:$sha",
             "browser_download_url":"https://github.com/15482105zl-wq/DustOra/releases/download/2.0.99/DustOra-2.0.99-arm64-v8a.apk"}]}"""
        assertEquals(2L, parseOpenAppLatest(ora, oraJson)!!.size)
        // First bad asset no longer abandons the rest; wrong-repo url skipped.
        val mixed = """{"tag_name":"v1.7.99","assets":[
            {"name":"bad.apk","size":0,"digest":"","browser_download_url":"https://github.com/15482105zl-wq/DustSkip/releases/download/v1.7.99/bad.apk"},
            {"name":"evil.apk","size":9,"digest":"sha256:$sha","browser_download_url":"https://github.com/evil/DustSkip/releases/download/v1.7.99/evil.apk"},
            {"name":"dustskip-v1.7.99-latest.apk","size":777,"digest":"sha256:$sha","browser_download_url":"https://github.com/15482105zl-wq/DustSkip/releases/download/v1.7.99/dustskip-v1.7.99-latest.apk"}]}"""
        assertEquals(777L, parseOpenAppLatest(skip, mixed)!!.size)
        assertFalse(isTestAssetName("dustskip-latest.apk"))
        assertTrue(isTestAssetName("dustskip-test.apk")); assertTrue(isTestAssetName("app-debug.apk"))
        assertFalse(readyHashOk("", sha)); assertFalse(readyHashOk(sha, null))
        assertTrue(readyHashOk(sha, sha.uppercase()))
    }

    @Test fun auditStrictParsing() {
        assertNull(parseRelease("not json")); assertNull(parseUpdateIndex("{"))
        assertNull(parseOpenAppLatest(OPEN_APPS[1], "[]"))
        assertTrue(parseConfig("not json").isEmpty())
        assertTrue(compareVersion("1.0.0-beta", "1.0.0") < 0)
        assertTrue(compareVersion("1.0.0", "1.0.0-rc1") > 0)
        assertTrue(isTestAssetName("app-beta.apk")); assertTrue(isTestAssetName("app-plugin.apk"))
        assertFalse(isTestAssetName("dustskip-v1.7.17.apk"))
        // traversal id/sha never yields a path segment with separators
        val evil = PkgEntry("../../evil", "1", 1, "../../x", emptyList(), null)
        assertFalse(cacheDirName(evil).contains("/")); assertFalse(cacheDirName(evil).contains(".."))
    }

    @Test fun downloadRoundsNeverStarveTailSources() {
        // 6 self-update addresses: bound-partial resumes eat a round per source,
        // cap must still let every source be tried (was fixed 4, tail starved).
        assertEquals(7, maxDownloadRounds(6))
        assertEquals(4, maxDownloadRounds(1))
        assertEquals(4, maxDownloadRounds(3))
        assertEquals(5, maxDownloadRounds(4))
    }

    @Test fun installedPinnedDoesNotKillDynamicDownload() {
        // Busy, target unresolved: never cancel.
        assertFalse(shouldClearOpenAppForInstalled("1.7.16", true, "", "", "1.7.16"))
        // Busy downloading dynamic 1.7.17, installed pinned 1.7.16: keep going.
        assertFalse(shouldClearOpenAppForInstalled("1.7.16", true, "", "1.7.17", "1.7.16"))
        // Installed reached the target: obsolete, clear.
        assertTrue(shouldClearOpenAppForInstalled("1.7.17", true, "", "1.7.17", "1.7.16"))
        assertTrue(shouldClearOpenAppForInstalled("1.7.17", false, "1.7.17", "", "1.7.16"))
        assertFalse(shouldClearOpenAppForInstalled(null, true, "", "1.7.17", "1.7.16"))
        assertEquals(listOf("dustskip.apk", "dustskip.apk.tmp", "dustskip.apk.tmp.src"),
            openAppCacheNames("dustskip"))
    }

    @Test fun cleanupRechecksFreshProtectedAndKeepsSidecar() {
        val dir = Files.createTempDirectory("openapps2").toFile()
        try {
            val now = System.currentTimeMillis()
            val stale = now - 8L * 24 * 3600 * 1000
            fun mk(name: String, mtime: Long) = java.io.File(dir, name).apply {
                writeText("x"); setLastModified(mtime) }
            // Sidecar stale but its tmp is fresh (live partial): binding must survive.
            val sidecar = mk("dustskip.apk.tmp.src", stale)
            val tmp = mk("dustskip.apk.tmp", now)
            // Becomes protected only after listing (fresh supplier): must survive.
            val late = mk("dustora.apk", stale)
            val stray = mk("oldapp.apk", stale)
            var calls = 0
            cleanupOpenAppCache(dir, null, {
                calls++; if (calls <= 1) emptySet() else setOf("dustora.apk")
            }, now)
            assertTrue(sidecar.exists()); assertTrue(tmp.exists())
            assertTrue(late.exists()); assertFalse(stray.exists())
        } finally { dir.deleteRecursively() }
    }

    @Test fun fetchConfigWithClosedTrackerFailsFast() {
        // Tracker closed (timeout/exit sweep): fetch must abandon before any
        // blocking socket read instead of wandering on.
        val tracker = ConnTracker<java.net.HttpURLConnection> { it.disconnect() }
        tracker.closeAndDisconnectAll()
        try {
            fetchConfig(listOf("https://cdn.jsdelivr.net/gh/x/y.json"), tracker = tracker)
            fail("closed tracker must abandon fetchConfig")
        } catch (e: java.io.IOException) {
            assertTrue(e.message!!.contains("abandoned"))
        }
    }

    @Test fun audit1025LogicFixes() {
        // Deep JSON rejected, brackets in strings ignored.
        assertFalse(jsonDepthOk("[".repeat(200) + "]".repeat(200)))
        assertTrue(jsonDepthOk("{\"a\":\"[{{[[\"}"))
        assertNull(parseRelease("[".repeat(500)))
        assertTrue(parseConfig("[".repeat(500)).isEmpty())
        // Over-long numeric version segment keeps true order.
        assertTrue(compareVersion("1.99999999999999999999999", "1.2") > 0)
        assertTrue(compareVersion("1.2", "1.99999999999999999999999") < 0)
        // Reservation update cannot grow past acquired.
        val pool = StorageReservations()
        val r = pool.tryAcquire(100, 1000)!!
        r.update(500); assertEquals(100L, pool.totalReserved())
        r.update(40); assertEquals(40L, pool.totalReserved())
        assertNull(pool.tryAcquire(2000, 1000))
        r.release(); assertEquals(0L, pool.totalReserved())
        // Tracker unregister drops finished connections.
        val gone = mutableListOf<String>()
        val tracker = ConnTracker<String> { gone.add(it) }
        assertTrue(tracker.register("a")); assertTrue(tracker.register("b"))
        tracker.unregister("a"); tracker.closeAndDisconnectAll()
        assertEquals(listOf("b"), gone)
        // Same-version merge only merges urls claiming the primary hash.
        val gh = ReleaseInfo("1.0.9", "", listOf("https://github.com/x"), 10, "a".repeat(64))
        val badMirror = ReleaseInfo("1.0.9", "", listOf("https://cdn.example/bad"), 10,
            "b".repeat(64), fromMirror = true)
        val goodMirror = ReleaseInfo("1.0.9", "", listOf("https://cdn.example/good"), 10,
            "a".repeat(64), fromMirror = true)
        val picked = pickLatestRelease(listOf(badMirror, goodMirror, gh))!!
        assertEquals("a".repeat(64), picked.apkSha256)
        assertTrue("https://cdn.example/good" in picked.apkUrls)
        assertFalse("https://cdn.example/bad" in picked.apkUrls)
        // Full entry gate rejects bad chunks (downloadPackage defence).
        fun entry(chunks: List<ChunkMeta>) =
            PkgEntry("gms", "1", 10, "a".repeat(64), chunks, null)
        val goodUrl = "https://cdn.jsdelivr.net/gh/15482105zl-wq/DustGo@packages/gms/part0"
        assertTrue(isValidPkgEntry(entry(listOf(ChunkMeta(10, "b".repeat(64), listOf(goodUrl))))))
        assertFalse(isValidPkgEntry(entry(listOf(ChunkMeta(0, "b".repeat(64), listOf(goodUrl))))))
        assertFalse(isValidPkgEntry(entry(listOf(ChunkMeta(10, "xyz", listOf(goodUrl))))))
        assertFalse(isValidPkgEntry(entry(listOf(ChunkMeta(10, "b".repeat(64), emptyList())))))
        assertFalse(isValidPkgEntry(entry(emptyList())))
    }

    @Test fun safeDeleteNeverFollowsSymlink() {
        val root = java.nio.file.Files.createTempDirectory("dustgo-safe").toFile()
        try {
            val outside = java.nio.file.Files.createTempDirectory("dustgo-out").toFile()
            val victim = java.io.File(outside, "keep.txt").apply { writeText("x") }
            val dir = java.io.File(root, "gms-old").apply { mkdirs() }
            java.io.File(dir, "part0").writeText("y")
            java.nio.file.Files.createSymbolicLink(
                java.io.File(dir, "link").toPath(), outside.toPath())
            safeDeleteRecursively(dir, root)
            assertFalse(dir.exists()); assertTrue(victim.exists())
            outside.deleteRecursively()
        } finally { root.deleteRecursively() }
    }

    @Test fun audit1026Fixes() {
        assertTrue(canPopInstaller(true, false, false))
        assertTrue(canPopInstaller(true, true, true))
        assertFalse(canPopInstaller(true, true, false))
        assertFalse(canPopInstaller(false, false, true))
        assertEquals(ChunkFailure.TRANSIENT, chunkFailureKind(-1, 10, false))
        assertEquals(ChunkFailure.TRANSIENT, chunkFailureKind(5, 10, false))
        assertEquals(ChunkFailure.DETERMINISTIC, chunkFailureKind(10, 10, false))
        // Download urls bound to our repos/asset names.
        OPEN_APPS.forEach { assertTrue(isAllowedDownloadUrl(it.downloadUrl)) }
        assertTrue(isAllowedDownloadUrl(
            "https://cdn.jsdelivr.net/gh/15482105zl-wq/DustGo@mirror/dustgo-1.0.26.apk"))
        assertFalse(isAllowedDownloadUrl(
            "https://cdn.jsdelivr.net/gh/15482105zl-wq/DustGo@mirror/other.apk"))
        assertFalse(isAllowedDownloadUrl(
            "https://github.com/15482105zl-wq/Other/releases/download/v1/x.apk"))
        assertFalse(isAllowedDownloadUrl(
            "https://github.com/15482105zl-wq/DustGo/releases/download/v1.0.26/DustGo-v1.0.26.apk?x=1"))
        // Hash-less non-mirror must not outrank verifiable mirror.
        val noHash = ReleaseInfo("1.0.9", "", listOf("https://github.com/x"), 10, "")
        val mirror = ReleaseInfo("1.0.9", "", listOf("https://cdn.example/g"), 10,
            "a".repeat(64), fromMirror = true)
        assertEquals("a".repeat(64), pickLatestRelease(listOf(noHash, mirror))!!.apkSha256)
        // Reservation grow-back refused when pool no longer fits.
        val pool = StorageReservations()
        val a = pool.tryAcquire(80, 100)!!
        assertTrue(a.update(10)); val b = pool.tryAcquire(60, 100)!!
        assertFalse(a.update(80) { 100L })
        assertTrue(a.update(30) { 100L })
        b.release(); assertTrue(a.update(80) { 100L })
    }

    @Test fun updatePhasesAreSingleFlight() {
        assertTrue(canStartUpdatePhase(false, false, false))
        // The original bug: check in flight let download/install start anyway.
        assertFalse(canStartUpdatePhase(true, false, false))
        assertFalse(canStartUpdatePhase(false, true, false))
        assertFalse(canStartUpdatePhase(false, false, true))
        assertFalse(canStartUpdatePhase(true, true, true))
    }

    @Test fun review1027Fixes() {
        // Extra / mismatched closing brackets are malformed, never cancel out.
        assertFalse(jsonDepthOk("}"))
        assertFalse(jsonDepthOk("{\"a\":1}}"))
        assertFalse(jsonDepthOk("{]"))
        assertFalse(jsonDepthOk("[}"))
        assertFalse(jsonDepthOk("{\"a\":1"))
        assertTrue(jsonDepthOk("{\"a\":[1,2]}"))
        assertTrue(jsonDepthOk("{\"a\":\"}]}\"}"))
        // Future-Android entry skipped alone; the rest of the config stands.
        val url = "https://cdn.jsdelivr.net/gh/15482105zl-wq/DustGo@packages/x/part000"
        fun pkg(id: String, android: Int?, version: String = "1") =
            """{"id":"$id","version":"$version","size":1,"sha256":"${"a".repeat(64)}",""" +
            (if (android != null) """"android":$android,""" else "") +
            """"chunks":[{"size":1,"sha256":"${"b".repeat(64)}","urls":["$url"]}]}"""
        val cfg = parseConfig("""{"packages":[${pkg("gsf", 14)},${pkg("gsf", 18, "18")},
            ${pkg("gms", null)},${pkg("vending", null)}]}""")
        assertEquals(3, cfg.size)
        assertTrue(cfg.none { (it.android ?: 0) > 17 })
        assertTrue(isValidConfig(cfg))
        // Newest config wins over a stale CDN copy; first (raw) wins ties.
        fun entries(gmsVersion: String) = listOf(
            PkgEntry("gsf", "14", 1, "a".repeat(64), emptyList(), 14),
            PkgEntry("gms", gmsVersion, 1, "a".repeat(64), emptyList(), null),
            PkgEntry("vending", "1", 1, "a".repeat(64), emptyList(), null))
        val stale = entries("26.44.32"); val fresh = entries("26.50.1")
        assertSame(fresh, pickNewestConfig(listOf(stale, fresh)))
        assertSame(fresh, pickNewestConfig(listOf(fresh, stale)))
        assertSame(stale, pickNewestConfig(listOf(stale, entries("26.44.32"))))
        assertNull(pickNewestConfig(emptyList()))
        // Reservation: grow-back needs fresh space; release really frees the pool.
        val pool = StorageReservations()
        val a = pool.tryAcquire(80, 100)!!
        assertTrue(a.update(10))
        val b = pool.tryAcquire(60, 100)!!
        assertFalse(a.update(80) { 100L }) // bad-chunk re-download must not oversell
        assertEquals(70L, pool.totalReserved())
        b.release()
        assertTrue(a.update(80) { 100L })
        a.release(); a.release() // idempotent, no leak
        assertEquals(0L, pool.totalReserved())
        assertFalse(a.update(10) { 100L }) // released reservation stays dead
        assertNotNull(pool.tryAcquire(100, 100))
        // 已装好 requires the pinned signer.
        val google = PINNED_CERTS["gms"]!!.first()
        assertEquals(Status.OK, evaluate("gms", info("26.44.32", certs = listOf(google)), 34, "26.44.32").first)
        assertEquals(Status.MISMATCH,
            evaluate("gms", info("99.0", certs = listOf("0".repeat(64))), 34, "26.44.32").first)
        assertEquals(Status.MISMATCH,
            evaluate("gms", info("99.0", certs = emptyList()), 34, "26.44.32").first)
        assertEquals(Status.MISMATCH,
            evaluate("gsf", info("14", certs = listOf("0".repeat(64))), 34, null).first)
    }

    @Test fun review1028Fixes() {
        // 416/full restart: held partial 80 of 100, only remainder 20 was
        // reserved; after deleting the partial the reservation must grow
        // back to the full 100 (cap), re-checked against fresh free space.
        val pool = StorageReservations()
        val a = pool.tryAcquire(20, 100, cap = 100)!!
        assertTrue(a.update(5) { 100L }) // resumed bytes land, reservation shrinks
        assertTrue(a.update(100) { 100L }) // partial deleted, full re-download
        assertEquals(100L, pool.totalReserved())
        // ...but never past the cap, and never overselling a concurrent holder.
        assertTrue(a.update(10_000) { 100_000L })
        assertEquals(100L, pool.totalReserved())
        val b = pool.tryAcquire(50, 150, cap = 50)!!
        assertTrue(a.update(10) { 150L })
        assertFalse(a.update(100) { 120L }) // 100 + b's 50 > 120 free: refused
        assertEquals(60L, pool.totalReserved())
        b.release()
        assertTrue(a.update(100) { 120L })
        a.release()
        // Fully-held file (need 0) still gets a usable cap for a restart.
        val c = pool.tryAcquire(0, 0, cap = 100)!!
        assertTrue(c.update(100) { 100L })
        c.release()
        assertEquals(0L, pool.totalReserved())
        // Default cap stays the initial need (package download behaviour).
        val d = pool.tryAcquire(30, 100)!!
        assertTrue(d.update(90) { 100L })
        assertEquals(30L, pool.totalReserved())
        d.release()
        // Assemble-tmp held bytes are not charged twice in the shortfall.
        val e = PkgEntry("gms", "1", 1000, "a".repeat(64), emptyList(), null)
        assertEquals(0L, spaceShortfall(e, 1000, 0, assembledHeldBytes = 1000))
        assertEquals(400L, spaceShortfall(e, 1000, 0, assembledHeldBytes = 600))
        // Config-version gate the chunk script now mirrors: no letters.
        assertTrue(isConfigVersion("14-13361510"))
        assertTrue(isConfigVersion("1.8.5.04"))
        assertFalse(isConfigVersion("1.0beta"))
        assertFalse(isConfigVersion("v1.0"))
        assertFalse(isConfigVersion("1.2.3.4.5.6.7"))
        assertTrue("gsf" in CONFIG_IDS && "other" !in CONFIG_IDS)
    }
}
