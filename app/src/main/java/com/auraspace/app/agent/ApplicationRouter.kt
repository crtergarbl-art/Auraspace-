package com.auraspace.app.agent

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import com.auraspace.app.model.SpaceItem
import com.auraspace.app.model.SpaceItemType
import java.net.URI

sealed class RouteResolution {
    data class MatchedWeb(val item: SpaceItem, val resolvedUrl: String) : RouteResolution()
    data class MatchedApp(val item: SpaceItem, val launchUrl: String? = null) : RouteResolution()
    data class BlockedUnregistered(val query: String, val reason: String) : RouteResolution()
}

/**
 * Routes task links, package identifiers, and app-switch requests strictly to
 * registered AuraSpace [SpaceItem]s. Unregistered apps and websites are never opened.
 */
object ApplicationRouter {

    fun resolveTarget(
        rawQueryOrUrl: String,
        registeredItems: List<SpaceItem>,
        packageManager: PackageManager? = null
    ): RouteResolution {
        val query = rawQueryOrUrl.trim()
        if (query.isEmpty()) {
            return RouteResolution.BlockedUnregistered(query, "Empty link or app target.")
        }
        if (registeredItems.isEmpty()) {
            return RouteResolution.BlockedUnregistered(
                query,
                "No applications or websites are registered in AuraSpace."
            )
        }

        // 1. Exact item ID or display name match
        registeredItems.firstOrNull {
            it.id.equals(query, ignoreCase = true) || it.name.equals(query, ignoreCase = true)
        }?.let { return toResolution(it, explicitUrl = null) }

        // 2. Direct package name or package/intent/market link
        val explicitPackage = extractExplicitPackageName(query)
        if (explicitPackage != null) {
            val matchedPkg = registeredItems.firstOrNull {
                it.type == SpaceItemType.INSTALLED_APP && it.target.equals(explicitPackage, ignoreCase = true)
            }
            return if (matchedPkg != null) {
                RouteResolution.MatchedApp(matchedPkg, launchUrl = if (query.contains("://")) query else null)
            } else {
                RouteResolution.BlockedUnregistered(
                    query,
                    "App '$explicitPackage' is not in the registered AuraSpace registry."
                )
            }
        }

        // 3. HTTP / HTTPS URL or domain matching registered WEB_APP entries
        val normalizedHttp = normalizeWebUrlCandidate(query)
        if (normalizedHttp != null) {
            val bestWeb = matchRegisteredWebApp(normalizedHttp, registeredItems)
            if (bestWeb != null) {
                return RouteResolution.MatchedWeb(bestWeb, normalizedHttp)
            }

            // 3b. Check if an HTTP/HTTPS deep link resolves to a registered INSTALLED_APP
            if (packageManager != null) {
                val appMatch = matchRegisteredAppByDeepLink(normalizedHttp, registeredItems, packageManager)
                if (appMatch != null) {
                    return RouteResolution.MatchedApp(appMatch, launchUrl = normalizedHttp)
                }
            }

            val host = runCatching { URI(normalizedHttp).host.orEmpty() }.getOrDefault(normalizedHttp)
            return RouteResolution.BlockedUnregistered(
                query,
                "Blocked '$host': website is not registered in AuraSpace. Add it in Space first."
            )
        }

        // 4. Custom-scheme deep link (only if resolved package is registered)
        if (query.contains("://") && packageManager != null) {
            val deepApp = matchRegisteredAppByDeepLink(query, registeredItems, packageManager)
            if (deepApp != null) {
                return RouteResolution.MatchedApp(deepApp, launchUrl = query)
            }
            return RouteResolution.BlockedUnregistered(
                query,
                "Blocked deep link '$query': target app is not registered in AuraSpace."
            )
        }

        // 5. Partial fuzzy name/package match against registered items
        val lower = query.lowercase()
        val fuzzy = registeredItems.firstOrNull {
            it.name.lowercase().contains(lower) || it.target.lowercase().contains(lower)
        }
        return if (fuzzy != null) {
            toResolution(fuzzy, explicitUrl = null)
        } else {
            RouteResolution.BlockedUnregistered(
                query,
                "Target '$query' is not registered in AuraSpace."
            )
        }
    }

    fun isWebNavigationAllowed(
        candidateUrl: String,
        activeTarget: SpaceItem?,
        registeredItems: List<SpaceItem>
    ): Boolean {
        val uri = runCatching { URI(candidateUrl.trim()) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme == "about") return true
        if (scheme != "http" && scheme != "https") return false
        val host = canonicalHost(uri.host.orEmpty())
        if (host.isEmpty()) return false

        val webTargets = buildList {
            if (activeTarget?.type == SpaceItemType.WEB_APP) add(activeTarget)
            registeredItems.filterTo(this) { it.type == SpaceItemType.WEB_APP }
        }
        return webTargets.any { item ->
            val itemUri = runCatching { URI(item.target) }.getOrNull() ?: return@any false
            val regHost = canonicalHost(itemUri.host.orEmpty())
            val portOk = if (itemUri.port > 0) effectivePort(uri) == effectivePort(itemUri) else true
            portOk && hostsBelongTogether(host, regHost)
        }
    }

    fun matchRegisteredWebApp(url: String, registeredItems: List<SpaceItem>): SpaceItem? {
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        val candidateHost = canonicalHost(uri.host.orEmpty())
        if (candidateHost.isEmpty()) return null
        val candidatePort = effectivePort(uri)
        val candidatePath = uri.path.orEmpty().trimEnd('/')

        return registeredItems
            .filter { it.type == SpaceItemType.WEB_APP }
            .mapNotNull { item ->
                val itemUri = runCatching { URI(item.target) }.getOrNull() ?: return@mapNotNull null
                val itemHost = canonicalHost(itemUri.host.orEmpty())
                if (itemHost.isEmpty()) return@mapNotNull null
                val itemPort = effectivePort(itemUri)
                if (itemUri.port > 0 && candidatePort != itemPort) {
                    return@mapNotNull null
                }
                val itemPath = itemUri.path.orEmpty().trimEnd('/')

                val hostScore = when {
                    candidateHost == itemHost -> 300
                    hostsBelongTogether(candidateHost, itemHost) -> 200
                    else -> 0
                }
                if (hostScore == 0) return@mapNotNull null
                val portBonus = if (candidatePort == itemPort) 50 else 0
                val pathBonus = if (itemPath.isNotEmpty() && candidatePath.startsWith(itemPath)) {
                    100 + itemPath.length
                } else {
                    0
                }
                item to (hostScore + portBonus + pathBonus)
            }
            .maxByOrNull { it.second }
            ?.first
    }

    private fun matchRegisteredAppByDeepLink(
        url: String,
        registeredItems: List<SpaceItem>,
        pm: PackageManager
    ): SpaceItem? {
        val registeredByPkg = registeredItems
            .filter { it.type == SpaceItemType.INSTALLED_APP }
            .associateBy { it.target.lowercase() }
        if (registeredByPkg.isEmpty()) return null

        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        val matches = runCatching {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
            }
        }.getOrDefault(emptyList())

        for (ri in matches) {
            val pkg = ri.activityInfo?.packageName?.lowercase() ?: continue
            registeredByPkg[pkg]?.let { return it }
        }
        return null
    }

    private fun toResolution(item: SpaceItem, explicitUrl: String?): RouteResolution {
        return when (item.type) {
            SpaceItemType.WEB_APP -> RouteResolution.MatchedWeb(item, explicitUrl ?: item.target)
            SpaceItemType.INSTALLED_APP -> RouteResolution.MatchedApp(item, explicitUrl)
        }
    }

    private fun extractExplicitPackageName(raw: String): String? {
        if (raw.startsWith("package://", ignoreCase = true)) {
            return raw.substringAfter("://").substringBefore('/').trim().takeIf { it.isNotEmpty() }
        }
        if (raw.startsWith("market://", ignoreCase = true)) {
            val uri = runCatching { Uri.parse(raw) }.getOrNull()
            return uri?.getQueryParameter("id")?.trim()?.takeIf { it.isNotEmpty() }
        }
        if (raw.startsWith("intent://", ignoreCase = true)) {
            val match = Regex(""";package=([a-zA-Z0-9._]+)""").find(raw)
            return match?.groupValues?.getOrNull(1)
        }
        // Raw Android package name (e.g., com.android.chrome, org.mozilla.firefox)
        if (!raw.contains("://") && !raw.contains('/') && PACKAGE_NAME_REGEX.matches(raw)) {
            // Disambiguate common web hostnames (.com/.org/.net/.io/.dev/.app at end) from Android packages
            val lastSeg = raw.substringAfterLast('.').lowercase()
            if (lastSeg !in COMMON_WEB_TLDS) {
                return raw
            }
        }
        return null
    }

    private fun normalizeWebUrlCandidate(raw: String): String? {
        if (raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true)) {
            return runCatching {
                val u = URI(raw)
                if (!u.host.isNullOrBlank()) u.toString() else null
            }.getOrNull()
        }
        if (!raw.contains("://") && raw.contains('.') && !raw.contains(' ')) {
            val firstSeg = raw.substringBefore('/').substringBefore('?').substringBefore('#')
            val tld = firstSeg.substringAfterLast('.').lowercase()
            if (tld in COMMON_WEB_TLDS || raw.contains('/')) {
                return runCatching {
                    val u = URI("https://$raw")
                    if (!u.host.isNullOrBlank()) u.toString() else null
                }.getOrNull()
            }
        }
        return null
    }

    private fun canonicalHost(host: String): String {
        var h = host.trim().lowercase().trimEnd('.')
        while (true) {
            when {
                h.startsWith("www.") -> h = h.removePrefix("www.")
                h.startsWith("m.") -> h = h.removePrefix("m.")
                h.startsWith("mobile.") -> h = h.removePrefix("mobile.")
                else -> return h
            }
        }
    }

    private fun effectivePort(uri: URI): Int {
        if (uri.port > 0) return uri.port
        return when (uri.scheme?.lowercase()) {
            "http" -> 80
            "https" -> 443
            else -> -1
        }
    }

    private fun hostsBelongTogether(a: String, b: String): Boolean {
        if (a.isEmpty() || b.isEmpty()) return false
        if (a == b) return true
        val rootA = registrableDomain(a)
        val rootB = registrableDomain(b)
        return rootA.isNotEmpty() && rootA == rootB
    }

    private fun registrableDomain(host: String): String {
        val parts = host.split('.').filter { it.isNotEmpty() }
        if (parts.size <= 2) return parts.joinToString(".")
        val lastTwo = "${parts[parts.size - 2]}.${parts[parts.size - 1]}"
        return if (lastTwo in SECOND_LEVEL_TLDS && parts.size >= 3) {
            "${parts[parts.size - 3]}.$lastTwo"
        } else {
            lastTwo
        }
    }

    private val PACKAGE_NAME_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+$")
    private val COMMON_WEB_TLDS = setOf(
        "com", "org", "net", "io", "ai", "dev", "app", "co", "edu", "gov",
        "uk", "de", "fr", "jp", "in", "ca", "au", "me", "info", "biz", "xyz"
    )
    private val SECOND_LEVEL_TLDS = setOf("co.uk", "org.uk", "co.jp", "com.au", "co.in", "com.br")
}
