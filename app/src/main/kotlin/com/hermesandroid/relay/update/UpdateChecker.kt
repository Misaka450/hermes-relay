package com.hermesandroid.relay.update

import com.hermesandroid.relay.BuildConfig
import com.hermesandroid.relay.data.BuildFlavor
import com.hermesandroid.relay.data.CandidateBuild
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * Sideload-only update checker.
 *
 * Fetches the latest Android GitHub release for this repo and returns an
 * [UpdateCheckResult]. Callers on `googlePlay` builds should treat this
 * as a no-op — the Play Store handles update delivery and the repo's
 * GitHub Releases also include CLI and plugin artifacts.
 *
 * Network + JSON runs on [Dispatchers.IO].
 *
 * Why a bespoke OkHttpClient instead of the relay/API shared ones:
 * - No bearer, no cert-pin — this is plain HTTPS to api.github.com.
 * - Modest timeouts (10s/15s/20s). The earlier 5s/5s/8s budget was too
 *   tight for the releases payload on slow mobile networks and surfaced
 *   as a bare "timeout" failure (test report 2026-12-10); 20s still
 *   bounds the background auto-check at startup.
 */
object UpdateChecker {
    private const val REPO_OWNER = "Codename-11"
    private const val REPO_NAME  = "hermes-relay"
    // per_page=30: enough to find the newest stable android-v* release
    // across the interleaved CLI/plugin tags, without downloading the
    // multi-MB 100-release payload on weak links.
    private const val RELEASES_URL =
        "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/releases?per_page=30"

    private const val USER_AGENT = "hermes-relay-android"

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Fetch the latest Android release and compare with the running build.
     *
     * On `googlePlay` flavour this always returns [UpdateCheckResult.UpToDate]
     * because the Play Store track owns update delivery — we don't want the
     * sideload banner showing up on Play installs.
     */
    suspend fun check(): UpdateCheckResult = withContext(Dispatchers.IO) {
        if (!shouldQueryStableReleases(BuildFlavor.isSideload, CandidateBuild.isCandidate)) {
            return@withContext UpdateCheckResult.UpToDate
        }

        val request = Request.Builder()
            .url(RELEASES_URL)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "$USER_AGENT/${BuildConfig.VERSION_NAME}")
            .build()

        try {
            http.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext UpdateCheckResult.Error(
                        "GitHub returned HTTP ${resp.code}"
                    )
                }
                val body = resp.body.string()
                if (body.isBlank()) {
                    return@withContext UpdateCheckResult.Error("Empty response body")
                }
                val release = json.decodeFromString<List<GitHubRelease>>(body)
                    .asSequence()
                    .filter { !it.prerelease }
                    .filter { isAndroidReleaseTag(it.tagName) }
                    .maxWithOrNull { a, b ->
                        compareVersions(releaseVersion(a.tagName), releaseVersion(b.tagName))
                    }
                    ?: return@withContext UpdateCheckResult.UpToDate

                val latest = releaseVersion(release.tagName)
                val current = BuildConfig.VERSION_NAME
                val cmp = compareVersions(current, latest)
                if (cmp >= 0) {
                    return@withContext UpdateCheckResult.UpToDate
                }

                val apkAsset = findSideloadApkAsset(release.assets)
                return@withContext UpdateCheckResult.Available(
                    AvailableUpdate(
                        latestVersion = latest,
                        currentVersion = current,
                        releasePageUrl = release.htmlUrl,
                        apkUrl = apkAsset?.browserDownloadUrl,
                        publishedAt = release.publishedAt,
                    )
                )
            }
        } catch (t: Throwable) {
            // OkHttp timeouts surface as a bare "timeout" message; that is
            // useless in the UI. Map it to a stable token the About screen
            // localizes ("Check failed: timeout" -> "Check failed: Network
            // timed out"). The token is language-neutral; the raw exception
            // is lost here only by design — no diagnostics call exists in
            // this layer and the banner is also shown by the manual check.
            val raw = t.message ?: t.javaClass.simpleName
            return@withContext UpdateCheckResult.Error(
                if (raw.contains("timeout", ignoreCase = true) ||
                    t is java.net.SocketTimeoutException ||
                    t is java.io.InterruptedIOException
                ) {
                    "timeout"
                } else {
                    raw
                }
            )
        }
    }

    internal fun shouldQueryStableReleases(
        isSideload: Boolean,
        isCandidate: Boolean,
    ): Boolean = isSideload && !isCandidate

    private fun isAndroidReleaseTag(tagName: String): Boolean {
        return tagName.startsWith("android-v") || LEGACY_ANDROID_TAG.matches(tagName)
    }

    private fun releaseVersion(tagName: String): String {
        return tagName
            .removePrefix("android-v")
            .removePrefix("v")
    }

    /**
     * Find the sideload APK asset. Our release artifacts are named
     * `hermes-relay-<version>-sideload-release.apk` via `archivesName` in
     * `app/build.gradle.kts` — see RELEASE.md.
     */
    private fun findSideloadApkAsset(assets: List<GitHubAsset>): GitHubAsset? {
        return assets.firstOrNull { asset ->
            val n = asset.name.lowercase()
            n.endsWith(".apk") && n.contains("sideload")
        }
    }

    private val LEGACY_ANDROID_TAG = Regex("""^v\d+\.\d+\.\d+(?:[-+].*)?$""")
}
