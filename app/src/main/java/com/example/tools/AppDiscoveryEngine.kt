package com.example.tools

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import com.example.domain.model.InstalledAppInfo
import kotlin.math.abs

/**
 * Real metadata for an installed, launchable Android app discovered via PackageManager.
 */
data class DiscoveredApp(
    val appName: String,
    val packageName: String,
    val canLaunch: Boolean,
    val activityName: String? = null,
    val isSystemApp: Boolean = false,
    val semanticTags: Set<String> = emptySet()
) {
    fun toInstalledAppInfo(): InstalledAppInfo = InstalledAppInfo(
        appName = appName,
        packageName = packageName,
        canLaunch = canLaunch
    )
}

sealed interface AppMatchResult {
    data class Exact(
        val app: DiscoveredApp,
        val confidence: Double,
        val matchReason: String
    ) : AppMatchResult

    data class Ambiguous(
        val candidates: List<ScoredAppCandidate>,
        val query: String
    ) : AppMatchResult

    data class NotFound(
        val query: String,
        val closestSuggestions: List<DiscoveredApp> = emptyList(),
        val reason: String
    ) : AppMatchResult
}

data class ScoredAppCandidate(
    val app: DiscoveredApp,
    val score: Double,
    val reason: String
)

/**
 * Pure matching, typo-tolerance, semantic category resolution, and ambiguity detection
 * operating over real PackageManager metadata (no hardcoded app-only short list).
 */
object AppDiscoveryMatcher {

    private val semanticKeywords: Map<String, Set<String>> = mapOf(
        "notes" to setOf("note", "notes", "memo", "memos", "keep", "notebook", "pad", "jot", "snotes", "onenote", "notion"),
        "browser" to setOf("browser", "chrome", "firefox", "edge", "brave", "opera", "internet", "safari", "web", "duckduckgo"),
        "gallery" to setOf("gallery", "photo", "photos", "picture", "pictures", "album", "image", "images", "immich"),
        "camera" to setOf("camera", "cam", "snap", "photo"),
        "calendar" to setOf("calendar", "schedule", "agenda", "events", "planner"),
        "clock" to setOf("clock", "alarm", "alarms", "timer", "stopwatch", "world clock"),
        "calculator" to setOf("calculator", "calc"),
        "music" to setOf("music", "spotify", "audio", "player", "podcast", "podcasts", "yt music", "tidal", "deezer"),
        "maps" to setOf("maps", "map", "navigation", "nav", "waze", "gps", "directions"),
        "settings" to setOf("settings", "preferences", "system settings", "config"),
        "files" to setOf("files", "file manager", "my files", "explorer", "documents", "downloads", "storage"),
        "email" to setOf("email", "mail", "gmail", "outlook", "inbox", "spark", "thunderbird"),
        "messages" to setOf("messages", "message", "sms", "text", "whatsapp", "telegram", "signal", "chat"),
        "phone" to setOf("phone", "dialer", "call", "contacts")
    )

    private val fillerWords = setOf(
        "my", "the", "app", "application", "open", "launch", "start", "find",
        "show", "go", "to", "me", "please", "on", "phone", "this"
    )

    fun inferSemanticTags(appName: String, packageName: String): Set<String> {
        val haystack = "${normalize(appName)} ${normalize(packageName.replace('.', ' '))}"
        val tokens = haystack.split(' ').filter { it.isNotBlank() }.toSet()
        return semanticKeywords.entries
            .filter { (_, keywords) ->
                keywords.any { kw ->
                    val normKw = normalize(kw)
                    if (normKw.contains(' ')) haystack.contains(normKw) else tokens.contains(normKw) || haystack.contains(normKw)
                }
            }
            .map { it.key }
            .toSet()
    }

    fun match(rawQuery: String, apps: List<DiscoveredApp>): AppMatchResult {
        val trimmed = rawQuery.trim()
        if (trimmed.isEmpty()) {
            return AppMatchResult.NotFound(
                query = rawQuery,
                reason = "Query was empty."
            )
        }
        if (apps.isEmpty()) {
            return AppMatchResult.NotFound(
                query = trimmed,
                reason = "No launchable apps were visible via PackageManager."
            )
        }

        // 1. Exact package name match
        apps.firstOrNull { it.packageName.equals(trimmed, ignoreCase = true) }?.let { exact ->
            return AppMatchResult.Exact(exact, confidence = 1.0, matchReason = "exact_package")
        }

        val normQuery = normalize(trimmed)
        val cleanedQuery = stripFillerWords(normQuery)
        val queryToUse = cleanedQuery.ifBlank { normQuery }
        val queryTokens = tokenize(queryToUse)
        val queryCategories = resolveQueryCategories(queryToUse, queryTokens)

        // 2. Exact normalized app label match
        val exactLabels = apps.filter { normalize(it.appName) == normQuery || normalize(it.appName) == queryToUse }
        if (exactLabels.size == 1) {
            return AppMatchResult.Exact(exactLabels.first(), confidence = 1.0, matchReason = "exact_name")
        } else if (exactLabels.size > 1) {
            return AppMatchResult.Ambiguous(
                candidates = exactLabels.map { ScoredAppCandidate(it, 1.0, "exact_name") },
                query = trimmed
            )
        }

        // 3. Score every visible app using label, package tokens, typo tolerance, and semantic tags
        val scored = apps.mapNotNull { app ->
            val candidate = scoreApp(app, queryToUse, queryTokens, queryCategories)
            if (candidate.score >= 0.45) candidate else null
        }.sortedWith(compareByDescending<ScoredAppCandidate> { it.score }.thenBy { it.app.appName.lowercase() })

        if (scored.isEmpty()) {
            val suggestions = apps.map { app ->
                val sim = bestTokenSimilarity(queryToUse, normalize(app.appName))
                app to sim
            }.filter { it.second >= 0.35 }
                .sortedByDescending { it.second }
                .take(3)
                .map { it.first }
            return AppMatchResult.NotFound(
                query = trimmed,
                closestSuggestions = suggestions,
                reason = "No visible launchable app matched \"$trimmed\"."
            )
        }

        val top = scored.first()
        val closeCompetitors = scored.drop(1).filter { (top.score - it.score) <= 0.08 && it.score >= 0.60 }
        return if (closeCompetitors.isNotEmpty() && top.score < 0.96) {
            AppMatchResult.Ambiguous(
                candidates = (listOf(top) + closeCompetitors).take(5),
                query = trimmed
            )
        } else {
            AppMatchResult.Exact(top.app, confidence = top.score, matchReason = top.reason)
        }
    }

    private fun scoreApp(
        app: DiscoveredApp,
        query: String,
        queryTokens: List<String>,
        queryCategories: Set<String>
    ): ScoredAppCandidate {
        val normLabel = normalize(app.appName)
        val normPkg = normalize(app.packageName.replace('.', ' ').replace('_', ' '))
        val labelTokens = tokenize(normLabel)
        val pkgTokens = tokenize(normPkg)
        val appTags = app.semanticTags.ifEmpty { inferSemanticTags(app.appName, app.packageName) }

        var bestScore = 0.0
        var reason = "partial"

        // Prefix / substring on label
        if (normLabel.startsWith(query) && query.length >= 3) {
            bestScore = maxOf(bestScore, 0.92)
            reason = "label_prefix"
        } else if (normLabel.contains(query) && query.length >= 3) {
            val ratio = (query.length.toDouble() / normLabel.length.coerceAtLeast(1)).coerceIn(0.0, 1.0)
            bestScore = maxOf(bestScore, 0.78 + 0.14 * ratio)
            reason = "label_substring"
        } else if (query.contains(normLabel) && normLabel.length >= 3) {
            bestScore = maxOf(bestScore, 0.80)
            reason = "query_contains_label"
        }

        // Token overlap (handles e.g. "samsung note" -> "Samsung Notes")
        if (queryTokens.isNotEmpty()) {
            var matchedWeight = 0.0
            queryTokens.forEach { qt ->
                val exactHit = labelTokens.any { it == qt || it == "${qt}s" || qt == "${it}s" }
                val pkgHit = pkgTokens.any { it == qt || it == "${qt}s" }
                val prefixHit = qt.length >= 3 && (labelTokens.any { it.startsWith(qt) } || pkgTokens.any { it.startsWith(qt) })
                val fuzzyHit = qt.length >= 4 && labelTokens.any { tokenSimilarity(qt, it) >= 0.75 }
                matchedWeight += when {
                    exactHit -> 1.0
                    prefixHit -> 0.88
                    pkgHit -> 0.82
                    fuzzyHit -> 0.78
                    else -> 0.0
                }
            }
            val tokenScore = matchedWeight / queryTokens.size
            if (tokenScore >= 0.65) {
                val weighted = (tokenScore * 0.94).coerceAtMost(0.95)
                if (weighted > bestScore) {
                    bestScore = weighted
                    reason = if (matchedWeight < queryTokens.size) "token_fuzzy" else "token_match"
                }
            }
        }

        // Whole-label typo tolerance (e.g. "samsng notes", "calender", "spotfy")
        val labelSim = tokenSimilarity(query, normLabel)
        if (labelSim >= 0.72) {
            val score = (labelSim * 0.90).coerceAtMost(0.90)
            if (score > bestScore) {
                bestScore = score
                reason = "typo_tolerant"
            }
        }

        // Semantic category match (e.g. "find my notes app", "open my browser")
        if (queryCategories.isNotEmpty() && appTags.any { it in queryCategories }) {
            val catScore = if (queryTokens.size <= 2) 0.76 else 0.66
            if (catScore > bestScore) {
                bestScore = catScore
                reason = "semantic_category"
            }
        }

        return ScoredAppCandidate(app = app, score = bestScore, reason = reason)
    }

    private fun resolveQueryCategories(query: String, tokens: List<String>): Set<String> {
        return semanticKeywords.entries
            .filter { (_, keywords) ->
                keywords.any { kw ->
                    val normKw = normalize(kw)
                    if (normKw.contains(' ')) {
                        query.contains(normKw)
                    } else {
                        tokens.any { it == normKw || it == "${normKw}s" || normKw == "${it}s" }
                    }
                }
            }
            .map { it.key }
            .toSet()
    }

    private fun stripFillerWords(normalized: String): String {
        val tokens = normalized.split(' ').filter { it.isNotBlank() && it !in fillerWords }
        return tokens.joinToString(" ")
    }

    private fun normalize(raw: String): String =
        raw.lowercase()
            .replace(Regex("""[^a-z0-9\s]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()

    private fun tokenize(normalized: String): List<String> =
        normalized.split(' ').filter { it.isNotBlank() }

    private fun bestTokenSimilarity(a: String, b: String): Double {
        val whole = tokenSimilarity(a, b)
        val bTokens = tokenize(b)
        val bestSingle = bTokens.maxOfOrNull { tokenSimilarity(a, it) } ?: 0.0
        return maxOf(whole, bestSingle)
    }

    internal fun tokenSimilarity(a: String, b: String): Double {
        if (a.isEmpty() && b.isEmpty()) return 1.0
        if (a.isEmpty() || b.isEmpty()) return 0.0
        if (a == b) return 1.0
        val maxLen = maxOf(a.length, b.length)
        if (abs(a.length - b.length) > (maxLen * 0.6)) return 0.0
        val dist = levenshtein(a, b)
        return (1.0 - dist.toDouble() / maxLen.toDouble()).coerceIn(0.0, 1.0)
    }

    internal fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        val prev = IntArray(b.length + 1) { it }
        val curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = minOf(
                    curr[j - 1] + 1,
                    prev[j] + 1,
                    prev[j - 1] + cost
                )
            }
            System.arraycopy(curr, 0, prev, 0, prev.size)
        }
        return prev[b.length]
    }
}

/**
 * Discovers real launchable apps on the device via PackageManager using flags = 0
 * (NOT MATCH_DEFAULT_ONLY, which filters out Samsung Notes and many real launcher apps).
 * Stays Google Play Creator Program compliant by relying on targeted `<queries>`.
 */
class AppDiscoveryEngine(
    private val context: Context
) {

    fun discoverLaunchableApps(): List<DiscoveredApp> {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        return runCatching {
            val resolveInfos = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(intent, 0)
            }
            resolveInfos.mapNotNull { info ->
                val activityInfo = info.activityInfo ?: return@mapNotNull null
                val pkg = activityInfo.packageName ?: return@mapNotNull null
                val label = info.loadLabel(pm)?.toString()?.trim()?.ifBlank { pkg } ?: pkg
                val isSystem = (activityInfo.applicationInfo?.flags ?: 0) and ApplicationInfo.FLAG_SYSTEM != 0
                val canLaunch = pm.getLaunchIntentForPackage(pkg) != null || activityInfo.exported
                DiscoveredApp(
                    appName = label,
                    packageName = pkg,
                    canLaunch = canLaunch,
                    activityName = activityInfo.name,
                    isSystemApp = isSystem,
                    semanticTags = AppDiscoveryMatcher.inferSemanticTags(label, pkg)
                )
            }
                .distinctBy { it.packageName }
                .sortedBy { it.appName.lowercase() }
        }.getOrDefault(emptyList())
    }

    fun resolve(query: String): AppMatchResult {
        val clean = query.trim()
        if (clean.isEmpty()) {
            return AppMatchResult.NotFound(query = query, reason = "Empty app query.")
        }
        val apps = discoverLaunchableApps()
        val matched = AppDiscoveryMatcher.match(clean, apps)
        if (matched !is AppMatchResult.NotFound) return matched

        // Fallback: check direct package lookup in case the app is targeted via <queries> without launcher category.
        val directPkg = lookupDirectPackage(clean)
        if (directPkg != null) {
            return AppMatchResult.Exact(directPkg, confidence = 1.0, matchReason = "direct_package_lookup")
        }
        return matched
    }

    private fun lookupDirectPackage(pkgName: String): DiscoveredApp? {
        if (!pkgName.contains('.')) return null
        val pm = context.packageManager
        return runCatching {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getApplicationInfo(pkgName, PackageManager.ApplicationInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getApplicationInfo(pkgName, 0)
            }
            val label = pm.getApplicationLabel(info)?.toString()?.ifBlank { pkgName } ?: pkgName
            val launch = pm.getLaunchIntentForPackage(pkgName)
            DiscoveredApp(
                appName = label,
                packageName = pkgName,
                canLaunch = launch != null,
                isSystemApp = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0,
                semanticTags = AppDiscoveryMatcher.inferSemanticTags(label, pkgName)
            )
        }.getOrNull()
    }
}
