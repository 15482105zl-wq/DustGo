package com.dustan.go
import org.junit.Assert.*
import org.junit.Test
class LogicTest {
    @Test fun missing() = assertEquals(Status.MISSING, evaluate("gms", null, 34, "26.44.32").first)
    @Test fun gsfMatch() = assertEquals(Status.OK, evaluate("gsf", "14", 34, null).first)
    @Test fun gsfMismatch() = assertEquals(Status.MISMATCH, evaluate("gsf", "12", 34, null).first)
    @Test fun gmsOutdated() = assertEquals(Status.OUTDATED, evaluate("gms", "24.01.1", 34, "26.44.32").first)
    @Test fun gmsOk() = assertEquals(Status.OK, evaluate("gms", "26.44.32", 34, "26.44.32").first)
    @Test fun releaseMap() { assertEquals(12, androidRelease(31)); assertEquals(14, androidRelease(34)); assertEquals(16, androidRelease(36)); assertEquals(17, androidRelease(37)) }
    @Test fun gsfNoWrongReleaseFallback() {
        val e = listOf(PkgEntry("gsf", "14", 1, "ab", listOf("https://a/1"), 14))
        assertNull(pickEntry(e, "gsf", 35))
    }
    @Test fun brand() { assertEquals(Brand.VIVO, brandOf("vivo", "iQOO")); assertEquals(Brand.HUAWEI, brandOf("HUAWEI", "HUAWEI")); assertEquals(Brand.OTHER, brandOf("Xiaomi", "Redmi")) }
    @Test fun expiry() { assertNotNull(expiryReminder(1, 31)); assertNotNull(expiryReminder(30, 31)); assertNull(expiryReminder(15, 31)) }
    @Test fun config() {
        val j = """{"packages":[{"id":"gsf","android":14,"version":"14","size":123,"sha256":"ab","chunks":["https://a/1","https://a/2"]},{"id":"gms","version":"26.44.32","size":9,"sha256":"cd","chunks":["https://b/1"]}]}"""
        val e = parseConfig(j); assertEquals(2, e.size); assertEquals(2, e[0].chunks.size)
        assertEquals("14", pickEntry(e, "gsf", 34)?.version)
    }
    @Test fun summaryOk() = assertTrue(summary(listOf(Status.OK, Status.OK, Status.OK)).contains("齐全"))
}
