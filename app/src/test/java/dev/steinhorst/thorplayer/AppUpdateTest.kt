package dev.steinhorst.thorplayer

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateTest {
    private val digest = "a".repeat(64)
    private val apkUrl = "${AppUpdate.REPOSITORY}/releases/download/v1.10.0/thor-player.apk"

    @Test
    fun onlyNewerStableVersionsAreOffered() {
        assertTrue(AppUpdate.isNewer("v1.10.0", "1.9.9"))
        assertTrue(AppUpdate.isNewer("v2.0.0", "1.99.99"))
        assertFalse(AppUpdate.isNewer("v1.10.0", "1.10.0"))
        assertFalse(AppUpdate.isNewer("v1.9.9", "1.10.0"))
        assertFalse(AppUpdate.isNewer("v1.10.0-rc.1", "1.9.9"))
        assertFalse(AppUpdate.isNewer("v01.10.0", "1.9.9"))
    }

    @Test
    fun installRequiresExpectedAssetAndDigestFromThisRelease() {
        val valid = AppUpdate.parse(release())
        assertTrue(valid.installable)
        assertEquals(apkUrl, valid.downloadUrl)
        assertEquals(digest, valid.digest)

        assertFalse(AppUpdate.parse(release(url = apkUrl.replace("v1.10.0", "v2.0.0"))).installable)
        assertFalse(AppUpdate.parse(release(url = apkUrl.replace("github.com", "example.org"))).installable)
        assertFalse(AppUpdate.parse(release(checksum = "")).installable)
        assertFalse(AppUpdate.parse(release(bytes = 0)).installable)
        assertFalse(AppUpdate.parse(release(bytes = 101L * 1024 * 1024)).installable)
    }

    @Test
    fun rateLimitWaitIsRoundedUpAndBounded() {
        assertEquals(2L, AppUpdate.retryMinutes("61", null, 0))
        assertEquals(1L, AppUpdate.retryMinutes(null, "90", 100))
        assertEquals(60L, AppUpdate.retryMinutes("999999", null, 0))
        assertEquals(null, AppUpdate.retryMinutes(null, null, 0))
    }

    @Test(expected = IllegalStateException::class)
    fun ignoresDraftEvenWhenTagLooksStable() {
        val draft = JSONObject(release()).put("draft", true)
        AppUpdate.parse(draft.toString())
    }

    private fun release(
        url: String = apkUrl, checksum: String = "sha256:$digest", bytes: Long = 4096,
    ): String = JSONObject()
        .put("tag_name", "v1.10.0")
        .put("assets", JSONArray().put(JSONObject()
            .put("name", "thor-player.apk")
            .put("browser_download_url", url)
            .put("size", bytes)
            .put("digest", checksum)))
        .toString()
}
