package me.rerere.myagent.web.routes

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The web file route used to serve anything under `filesDir`: a client that could reach the API
 * read `datastore/` (every provider API key, in clear text), `logs/` and `known_hosts` through the
 * same endpoint that serves chat attachments. The allow-list is pure so it stays tested here.
 */
class FilesRoutesPathTest {

    @Test
    fun `managed file folders are servable`() {
        assertTrue(isServableFilePath("upload/2026/photo.png"))
        assertTrue(isServableFilePath("images/abc.jpg"))
        assertTrue(isServableFilePath("videos/abc.mp4"))
        assertTrue(isServableFilePath("tool_outputs/abc.txt"))
        assertTrue(isServableFilePath("skills/demo/index.js"))
        assertTrue(isServableFilePath("fonts/ui.ttf"))
    }

    @Test
    fun `app internals are not servable`() {
        assertFalse(isServableFilePath("datastore/settings.preferences_pb"))
        assertFalse(isServableFilePath("logs/app.log"))
        assertFalse(isServableFilePath("known_hosts"))
        assertFalse(isServableFilePath("browser-profile/Default/Cookies"))
        assertFalse(isServableFilePath("database/app.db"))
    }

    @Test
    fun `traversal and absolute paths are rejected`() {
        assertFalse(isServableFilePath("../datastore/x"))
        assertFalse(isServableFilePath("upload/../../datastore/x"))
        assertFalse(isServableFilePath("/data/data/com.myagent.app/files/upload/a.png"))
    }
}
