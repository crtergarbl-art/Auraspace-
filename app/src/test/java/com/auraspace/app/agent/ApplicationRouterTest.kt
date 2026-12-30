package com.auraspace.app.agent

import com.auraspace.app.model.SpaceItem
import com.auraspace.app.model.SpaceItemType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ApplicationRouterTest {

    private val portalRoot = SpaceItem(
        id = "web_portal",
        name = "Task Portal",
        type = SpaceItemType.WEB_APP,
        target = "https://portal.example.com"
    )
    private val portalAdmin = SpaceItem(
        id = "web_admin",
        name = "Admin Portal",
        type = SpaceItemType.WEB_APP,
        target = "https://portal.example.com/admin"
    )
    private val notesApp = SpaceItem(
        id = "app_notes",
        name = "Field Notes",
        type = SpaceItemType.INSTALLED_APP,
        target = "com.example.notes"
    )
    private val registry = listOf(portalRoot, portalAdmin, notesApp)

    @Test
    fun `resolveTarget matches registered web host with longest path priority`() {
        val res = ApplicationRouter.resolveTarget(
            "https://www.portal.example.com/admin/users?page=2",
            registry
        )
        assertTrue(res is RouteResolution.MatchedWeb)
        val matched = res as RouteResolution.MatchedWeb
        assertEquals("web_admin", matched.item.id)
        assertEquals("https://www.portal.example.com/admin/users?page=2", matched.resolvedUrl)
    }

    @Test
    fun `resolveTarget matches registered installed app by name package and market link`() {
        val byName = ApplicationRouter.resolveTarget("Field Notes", registry)
        assertTrue(byName is RouteResolution.MatchedApp)
        assertEquals("app_notes", (byName as RouteResolution.MatchedApp).item.id)

        val byPkg = ApplicationRouter.resolveTarget("com.example.notes", registry)
        assertTrue(byPkg is RouteResolution.MatchedApp)
        assertEquals("app_notes", (byPkg as RouteResolution.MatchedApp).item.id)

        val byMarket = ApplicationRouter.resolveTarget("market://details?id=com.example.notes", registry)
        assertTrue(byMarket is RouteResolution.MatchedApp)
        assertEquals("app_notes", (byMarket as RouteResolution.MatchedApp).item.id)
    }

    @Test
    fun `resolveTarget strictly blocks unregistered websites and unregistered apps`() {
        val unknownSite = ApplicationRouter.resolveTarget("https://evil.unregistered.org/login", registry)
        assertTrue(unknownSite is RouteResolution.BlockedUnregistered)

        val unknownDomain = ApplicationRouter.resolveTarget("github.com/trending", registry)
        assertTrue(unknownDomain is RouteResolution.BlockedUnregistered)

        val unknownPkg = ApplicationRouter.resolveTarget("package://com.unknown.bank", registry)
        assertTrue(unknownPkg is RouteResolution.BlockedUnregistered)

        val intentPkg = ApplicationRouter.resolveTarget(
            "intent://open#Intent;scheme=https;package=com.unregistered.wallet;end",
            registry
        )
        assertTrue(intentPkg is RouteResolution.BlockedUnregistered)
    }

    @Test
    fun `isWebNavigationAllowed permits same registrable domain and blocks external domains`() {
        assertTrue(
            ApplicationRouter.isWebNavigationAllowed(
                "https://auth.portal.example.com/oauth/callback",
                portalRoot,
                registry
            )
        )
        assertTrue(
            ApplicationRouter.isWebNavigationAllowed(
                "about:blank",
                portalRoot,
                registry
            )
        )
        assertFalse(
            ApplicationRouter.isWebNavigationAllowed(
                "https://external-ads.com/redirect",
                portalRoot,
                registry
            )
        )
        assertFalse(
            ApplicationRouter.isWebNavigationAllowed(
                "javascript:alert(1)",
                portalRoot,
                registry
            )
        )
    }
}
