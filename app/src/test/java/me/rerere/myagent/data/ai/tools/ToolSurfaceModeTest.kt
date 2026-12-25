package me.rerere.myagent.data.ai.tools

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Boundary tests for the tool-surface threshold.
 *
 * The bug this guards: AUTO counted only the local half of the surface, so an assistant with
 * 20 local tools that also shipped a dozen plugin schemas stayed "direct" while 32 schemas
 * went out every turn. The fix is that the caller passes the total; these tests pin the
 * boundaries so a later refactor cannot quietly move them.
 */
class ToolSurfaceModeTest {

    @Test
    fun `auto keeps a small surface direct`() {
        assertFalse(decideCatalog(ToolSurfaceMode.AUTO, 0))
        assertFalse(decideCatalog(ToolSurfaceMode.AUTO, TOOL_SURFACE_AUTO_DIRECT_MAX - 1))
        assertFalse(decideCatalog(ToolSurfaceMode.AUTO, TOOL_SURFACE_AUTO_DIRECT_MAX))
    }

    @Test
    fun `auto catalogues one tool past the threshold`() {
        assertTrue(decideCatalog(ToolSurfaceMode.AUTO, TOOL_SURFACE_AUTO_DIRECT_MAX + 1))
        assertTrue(decideCatalog(ToolSurfaceMode.AUTO, 81))
    }

    @Test
    fun `direct honours the explicit choice up to the hard cap`() {
        assertFalse(decideCatalog(ToolSurfaceMode.DIRECT, TOOL_SURFACE_HARD_DIRECT_MAX))
        assertTrue(decideCatalog(ToolSurfaceMode.DIRECT, TOOL_SURFACE_HARD_DIRECT_MAX + 1))
    }

    @Test
    fun `progressive always catalogues regardless of size`() {
        assertTrue(decideCatalog(ToolSurfaceMode.PROGRESSIVE_CATALOG, 0))
        assertTrue(decideCatalog(ToolSurfaceMode.PROGRESSIVE_CATALOG, 196))
    }

    @Test
    fun `the explicit modes differ only inside the safety-valve window`() {
        // Between the AUTO threshold and the hard cap, AUTO catalogues and DIRECT does not —
        // that window is the whole point of having two explicit modes. It must stay a window:
        // AUTO's limit below DIRECT's, never the other way round.
        assertTrue(TOOL_SURFACE_AUTO_DIRECT_MAX < TOOL_SURFACE_HARD_DIRECT_MAX)
        assertTrue(decideCatalog(ToolSurfaceMode.AUTO, TOOL_SURFACE_AUTO_DIRECT_MAX + 1))
        assertFalse(decideCatalog(ToolSurfaceMode.DIRECT, TOOL_SURFACE_AUTO_DIRECT_MAX + 1))
    }
}
