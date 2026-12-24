package com.ttxz.autoslide.core

import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.util.Log
import com.ttxz.autoslide.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL

/**
 * 检查更新：同时读取 GitHub Releases 与 Gitee Releases 的公开接口，不上传任何本地数据。
 *
 * 选源流程：
 *  1. 并发请求两边 Release 元数据（连接 4s / 读取 5s）；
 *  2. 两边都有新版本时，对**实际 APK 下载地址**并发做小流量测速：GET 读取前 128KB（最长 3s），
 *     不再用 API 响应速度去猜下载速度；
 *  3. 版本不同时优先更高版本（前提是该源 APK 测速可用，否则回退另一边）；
 *     版本相同时选实测更快的源；若两边测速差距在 15% 以内，优先沿用上次使用的源，避免来回抖动；
 *  4. 下载阶段使用系统 DownloadManager，主源失败时自动切到备用源重试一次。
 *
 * 版本判断优先取 Release 附件名里的 `-b<versionCode>-release.apk`，
 * 这样和本项目的版本号定义（app/build.gradle.kts）完全一致；
 * 若将来附件命名变化，则回退为对比语义化版本号（versionName）。
 */
object UpdateManager {

    private const val TAG = "AutoSlideUpdate"

    // 发行仓库：如果 Gitee 用户名和 GitHub 不一致，只改这一行即可
    private const val GITHUB_REPO = "ttxz/AutoSlide"
    private const val GITEE_REPO = "DriveSpark/AutoSlide"

    private const val GITHUB_LATEST_API =
        "https://api.github.com/repos/$GITHUB_REPO/releases/latest"
    private const val GITEE_LATEST_API =
        "https://gitee.com/api/v5/repos/$GITEE_REPO/releases/latest"
    private const val GITEE_RELEASE_API =
        "https://gitee.com/api/v5/repos/$GITEE_REPO/releases"
    private const val GITEE_WEB =
        "https://gitee.com/$GITEE_REPO"

    private const val CONNECT_TIMEOUT_MS = 4_000
    private const val READ_TIMEOUT_MS = 5_000

    // ---- APK 下载测速参数 ----
    private const val PROBE_BYTES = 128 * 1024
    private const val PROBE_CONNECT_TIMEOUT_MS = 2_500
    private const val PROBE_READ_TIMEOUT_MS = 2_500
    private const val PROBE_MAX_MS = 3_000L
    /** 两个源测速差距不超过 15% 时沿用上次使用的源，避免网络抖动导致源反复切换 */
    private const val SAME_SOURCE_TOLERANCE_PERCENT = 15L

    private val VERSION_CODE_IN_NAME = Regex("-b(\\d+)-release\\.apk$", RegexOption.IGNORE_CASE)
    private val VERSION_NAME_IN_NAME = Regex("-v([0-9]+(?:\\.[0-9]+)*)-", RegexOption.IGNORE_CASE)

    data class ReleaseInfo(
        val versionCode: Int,
        val versionName: String,
        val title: String,
        val notes: String,
        val apkUrl: String,
        val apkName: String,
        val apkSize: Long,
        val releaseUrl: String,
        /** 命中的更新源：`GitHub` 或 `Gitee` */
        val source: String,
        /** 实测下载速度文案，例如 `1.2 MB/s`；单源未探测时为空 */
        val speedText: String? = null,
        /** 备用源：当前下载源失败时自动切换重试 */
        val fallbackSource: String? = null,
        val fallbackApkUrl: String? = null,
        val fallbackApkName: String? = null,
        val fallbackVersionName: String? = null,
    )

    data class RetryResult(val id: Long, val source: String)

    class UpdateException(message: String) : Exception(message)

    private data class ApkAsset(
        val name: String,
        val url: String,
        val size: Long,
    )

    private data class SourceResult(
        val info: ReleaseInfo?,
        val elapsedMs: Long,
    )

    private data class Candidate(
        val info: ReleaseInfo,
        val elapsedMs: Long,
    )

    private data class ProbeResult(
        val ok: Boolean,
        val bytes: Long,
        val elapsedMs: Long,
        val bytesPerSec: Long,
        val error: String? = null,
    )

    private data class Scored(
        val candidate: Candidate,
        val probe: ProbeResult,
    )

    /** 在主线程之外并发请求 GitHub / Gitee；没有新版本时返回 null。 */
    suspend fun checkLatestRelease(
        ctx: Context,
        currentVersionCode: Int,
        currentVersionName: String,
    ): ReleaseInfo? = withContext(Dispatchers.IO) {
        val preferredSource = Prefs.preferredUpdateSource(ctx)
        val githubDeferred = async {
            runCatching { fetchGitHub(currentVersionCode, currentVersionName) }
        }
        val giteeDeferred = async {
            runCatching { fetchGitee(currentVersionCode, currentVersionName) }
        }
        val githubResult = githubDeferred.await()
        val giteeResult = giteeDeferred.await()

        val githubOut = githubResult.getOrNull()
        val giteeOut = giteeResult.getOrNull()
        if (githubOut == null && giteeOut == null) {
            val githubError = githubResult.exceptionOrNull()?.message ?: "未知错误"
            val giteeError = giteeResult.exceptionOrNull()?.message ?: "未知错误"
            throw UpdateException("GitHub: $githubError；Gitee: $giteeError")
        }

        val candidates = buildList {
            githubOut?.info?.let { add(Candidate(it, githubOut.elapsedMs)) }
            giteeOut?.info?.let { add(Candidate(it, giteeOut.elapsedMs)) }
        }
        if (candidates.isEmpty()) return@withContext null
        if (candidates.size == 1) return@withContext candidates[0].info

        chooseWithProbe(ctx, candidates, currentVersionName, preferredSource)
    }

    /** 两边都有新版本：对实际 APK 地址并发测速后再决定用哪个源。 */
    private suspend fun chooseWithProbe(
        ctx: Context,
        candidates: List<Candidate>,
        currentVersionName: String,
        preferredSource: String,
    ): ReleaseInfo {
        val userAgent = "AutoSlide/$currentVersionName"
        val probes = coroutineScope {
            candidates
                .map { c -> async { probeApk(c.info.source, c.info.apkUrl, userAgent) } }
                .awaitAll()
        }
        val scored = candidates.mapIndexed { i, c -> Scored(c, probes[i]) }
        val a = scored[0]
        val b = scored[1]

        val chosen = if (!sameReleaseVersion(a.candidate.info, b.candidate.info)) {
            val newer = if (isNewerRelease(a.candidate.info, b.candidate.info)) a else b
            val older = if (newer === a) b else a
            when {
                newer.probe.ok -> newer
                older.probe.ok -> {
                    Log.i(
                        TAG,
                        "最新版本 V${newer.candidate.info.versionName} 测速不可用，回退到 V${older.candidate.info.versionName}",
                    )
                    older
                }
                else -> pickByPreferenceOrLatency(listOf(a, b), preferredSource)
            }
        } else {
            val usable = listOf(a, b).filter { it.probe.ok }
            when (usable.size) {
                2 -> {
                    val sorted = usable.sortedByDescending { it.probe.bytesPerSec }
                    val best = sorted[0]
                    val second = sorted[1]
                    val withinTolerance = second.probe.bytesPerSec * 100L >=
                        best.probe.bytesPerSec * (100L - SAME_SOURCE_TOLERANCE_PERCENT)
                    if (withinTolerance && preferredSource == second.candidate.info.source) {
                        second
                    } else {
                        best
                    }
                }
                1 -> usable[0]
                else -> pickByPreferenceOrLatency(listOf(a, b), preferredSource)
            }
        }

        val other = if (chosen === a) b else a
        val base = chosen.candidate.info
        val speedText = if (chosen.probe.ok && chosen.probe.bytesPerSec > 0) {
            formatSpeed(chosen.probe.bytesPerSec)
        } else {
            null
        }
        Log.i(
            TAG,
            "检查更新：" + scored.joinToString { s ->
                "${s.candidate.info.source}(v${s.candidate.info.versionName}, " +
                    "api=${s.candidate.elapsedMs}ms, 测速=" +
                    (if (s.probe.ok) "${s.probe.bytes}B/${s.probe.elapsedMs}ms=${formatSpeed(s.probe.bytesPerSec)}"
                    else "失败(${s.probe.error ?: "unknown"})") + ")"
            } + " -> 选择 ${base.source}" + (speedText?.let { "（$it）" } ?: ""),
        )

        return base.copy(
            speedText = speedText,
            fallbackSource = other.candidate.info.source,
            fallbackApkUrl = other.candidate.info.apkUrl,
            fallbackApkName = other.candidate.info.apkName,
            fallbackVersionName = other.candidate.info.versionName,
        )
    }

    private fun pickByPreferenceOrLatency(items: List<Scored>, preferredSource: String): Scored =
        items.firstOrNull { it.candidate.info.source == preferredSource }
            ?: items.minByOrNull { it.candidate.elapsedMs }
            ?: items[0]

    /**
     * 对 APK 真实下载地址测速：请求前 128KB，统计含 TTFB 的有效吞吐。
     * Gitee 附件地址可能忽略 Range 返回完整 200 响应，这里读满 128KB 就主动断开，避免下载整包。
     */
    private fun probeApk(source: String, url: String, userAgent: String): ProbeResult {
        val startedNs = System.nanoTime()
        var conn: HttpURLConnection? = null
        var bytes = 0L
        var httpOk = false
        var error: String? = null
        try {
            var current = URL(url)
            var redirects = 0
            while (true) {
                val c = current.openConnection() as HttpURLConnection
                conn = c
                c.connectTimeout = PROBE_CONNECT_TIMEOUT_MS
                c.readTimeout = PROBE_READ_TIMEOUT_MS
                c.instanceFollowRedirects = false
                c.requestMethod = "GET"
                c.setRequestProperty("Range", "bytes=0-${PROBE_BYTES - 1}")
                c.setRequestProperty("Accept-Encoding", "identity")
                c.setRequestProperty("User-Agent", userAgent)
                c.setRequestProperty("Cache-Control", "no-cache")
                val code = c.responseCode
                if (code in 300..399) {
                    val loc = c.getHeaderField("Location")
                    c.disconnect()
                    conn = null
                    if (loc.isNullOrBlank() || redirects >= 5) throw UpdateException("重定向异常")
                    redirects += 1
                    current = URL(current, loc)
                    continue
                }
                if (code !in 200..299) throw UpdateException("HTTP $code")
                val contentType = c.contentType.orEmpty().lowercase()
                if (contentType.contains("text/html")) throw UpdateException("返回网页而非安装包")
                httpOk = true
                val input = c.inputStream
                try {
                    val buf = ByteArray(16 * 1024)
                    while (bytes < PROBE_BYTES) {
                        val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
                        if (elapsedMs >= PROBE_MAX_MS) break
                        val want = minOf(buf.size.toLong(), PROBE_BYTES - bytes).toInt()
                        val n = try {
                            input.read(buf, 0, want)
                        } catch (_: SocketTimeoutException) {
                            break
                        }
                        if (n <= 0) break
                        bytes += n
                    }
                } finally {
                    runCatching { input.close() }
                }
                break
            }
        } catch (t: Throwable) {
            error = t.message ?: t.javaClass.simpleName
        } finally {
            runCatching { conn?.disconnect() }
        }
        val elapsedNs = (System.nanoTime() - startedNs).coerceAtLeast(1L)
        val elapsedMs = (elapsedNs / 1_000_000L).coerceAtLeast(1L)
        val bytesPerSec = bytes * 1_000_000_000L / elapsedNs
        val ok = httpOk && bytes > 0L
        val result = ProbeResult(ok, bytes, elapsedMs, bytesPerSec, error)
        Log.i(
            TAG,
            if (ok) {
                "测速 $source：${result.bytes}B/${result.elapsedMs}ms = ${formatSpeed(result.bytesPerSec)}"
            } else {
                "测速 $source：失败（${error ?: "无数据"}）"
            },
        )
        return result
    }

    private fun fetchGitHub(
        currentVersionCode: Int,
        currentVersionName: String,
    ): SourceResult {
        val startedNs = System.nanoTime()
        val body = httpGetText(
            GITHUB_LATEST_API,
            accept = "application/vnd.github+json",
            userAgent = "AutoSlide/$currentVersionName",
        )
        val json = JSONObject(body)
        val tag = json.optString("tag_name").orEmpty()
        val asset = findApkAsset(json.optJSONArray("assets"))
            ?: throw UpdateException("Release 中没有找到 APK 安装包")
        return buildSourceResult(
            source = "GitHub",
            tag = tag,
            title = json.optString("name").ifBlank { tag },
            notes = json.optString("body").orEmpty(),
            releaseUrl = json.optString("html_url").ifBlank {
                "https://github.com/$GITHUB_REPO/releases/tag/$tag"
            },
            asset = asset,
            currentVersionCode = currentVersionCode,
            currentVersionName = currentVersionName,
            startedNs = startedNs,
        )
    }

    private fun fetchGitee(
        currentVersionCode: Int,
        currentVersionName: String,
    ): SourceResult {
        val startedNs = System.nanoTime()
        val body = httpGetText(
            GITEE_LATEST_API,
            accept = "application/json",
            userAgent = "AutoSlide/$currentVersionName",
        )
        val json = JSONObject(body)
        val tag = json.optString("tag_name").orEmpty()
        val title = json.optString("name").ifBlank { tag }
        val notes = json.optString("body").orEmpty()
        val releaseId = json.optLong("id", 0L)
        val releaseUrl = json.optString("html_url").ifBlank {
            if (tag.isNotBlank()) "$GITEE_WEB/releases/tag/$tag" else "$GITEE_WEB/releases"
        }

        // Gitee 的 APK 通常作为附件上传，不在 assets（assets 里多是源码 zip/tar.gz）；
        // assets 里偶尔有 APK 但缺 size，这时也去附件接口补一次信息。
        var asset = findApkAsset(json.optJSONArray("assets"))
        if (releaseId > 0L && (asset == null || asset.size <= 0L)) {
            val attachBody = runCatching {
                httpGetText(
                    "$GITEE_RELEASE_API/$releaseId/attach_files?per_page=100",
                    accept = "application/json",
                    userAgent = "AutoSlide/$currentVersionName",
                )
            }.getOrNull()
            if (attachBody != null) {
                val attachAsset = runCatching {
                    findApkAsset(JSONArray(attachBody))
                }.getOrNull()
                if (attachAsset != null) asset = attachAsset
            }
        }
        if (asset == null) throw UpdateException("Release 中没有找到 APK 安装包")

        return buildSourceResult(
            source = "Gitee",
            tag = tag,
            title = title,
            notes = notes,
            releaseUrl = releaseUrl,
            asset = asset,
            currentVersionCode = currentVersionCode,
            currentVersionName = currentVersionName,
            startedNs = startedNs,
        )
    }

    private fun buildSourceResult(
        source: String,
        tag: String,
        title: String,
        notes: String,
        releaseUrl: String,
        asset: ApkAsset,
        currentVersionCode: Int,
        currentVersionName: String,
        startedNs: Long,
    ): SourceResult {
        val releaseCode = VERSION_CODE_IN_NAME.find(asset.name)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val releaseName = VERSION_NAME_IN_NAME.find(asset.name)?.groupValues?.get(1)
            ?: tag.removePrefix("v").ifBlank { "?" }

        val hasNewerCode = releaseCode > currentVersionCode
        val hasNewerName = releaseCode <= 0 && compareVersionNames(releaseName, currentVersionName) > 0
        val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
        if (!hasNewerCode && !hasNewerName) return SourceResult(null, elapsedMs)

        return SourceResult(
            info = ReleaseInfo(
                versionCode = releaseCode,
                versionName = releaseName,
                title = title,
                notes = notes,
                apkUrl = asset.url,
                apkName = asset.name,
                apkSize = asset.size,
                releaseUrl = releaseUrl,
                source = source,
            ),
            elapsedMs = elapsedMs,
        )
    }

    private fun findApkAsset(array: JSONArray?): ApkAsset? {
        if (array == null) return null
        var fallback: ApkAsset? = null
        for (i in 0 until array.length()) {
            val a = array.optJSONObject(i) ?: continue
            val name = a.optString("name").orEmpty()
            val rawUrl = a.optString("browser_download_url").orEmpty()
            if (rawUrl.isBlank()) continue
            val url = normalizeDownloadUrl(rawUrl)
            val item = ApkAsset(name, url, a.optLong("size", 0L))
            if (name.endsWith("-release.apk", ignoreCase = true)) return item
            if (fallback == null && name.endsWith(".apk", ignoreCase = true)) fallback = item
        }
        return fallback
    }

    private fun normalizeDownloadUrl(url: String): String = when {
        url.startsWith("http://") || url.startsWith("https://") -> url
        url.startsWith("/") -> "https://gitee.com$url"
        else -> url
    }

    private fun isNewerRelease(a: ReleaseInfo, b: ReleaseInfo): Boolean {
        if (a.versionCode > 0 || b.versionCode > 0) return a.versionCode > b.versionCode
        return compareVersionNames(a.versionName, b.versionName) > 0
    }

    private fun sameReleaseVersion(a: ReleaseInfo, b: ReleaseInfo): Boolean =
        !isNewerRelease(a, b) && !isNewerRelease(b, a)

    private fun httpGetText(url: String, accept: String, userAgent: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.setRequestProperty("Accept", accept)
            conn.setRequestProperty("User-Agent", userAgent)
            conn.requestMethod = "GET"
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) throw UpdateException("HTTP $code")
            return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun apkFileNameFromUrl(url: String): String =
        url.substringBefore('?')
            .substringBefore('#')
            .substringAfterLast('/')
            .ifBlank { "AutoSlide-update.apk" }

    private fun buildDownloadRequest(
        ctx: Context,
        url: String,
        fileName: String,
        versionName: String,
    ): DownloadManager.Request {
        val req = DownloadManager.Request(Uri.parse(url)).apply {
            setTitle(ctx.getString(R.string.check_update_found_title, versionName.ifBlank { "新版本" }))
            setDescription(ctx.getString(R.string.check_update_downloading))
            setMimeType("application/vnd.android.package-archive")
            setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
            setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            setAllowedOverMetered(true)
            setAllowedOverRoaming(true)
        }
        return req
    }

    /** 下载队列入队；返回 DownloadManager 的任务 ID，并记录备用下载源。 */
    fun enqueueDownload(ctx: Context, info: ReleaseInfo): Long {
        val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        // 清理上一次未完成的同版本下载，避免重复堆积
        val oldId = Prefs.pendingUpdateId(ctx)
        if (oldId >= 0) runCatching { dm.remove(oldId) }
        Prefs.clearPendingUpdateFallback(ctx)

        val fileName = info.apkName.ifBlank {
            if (info.apkUrl.substringBefore('?').endsWith(".apk", ignoreCase = true)) {
                apkFileNameFromUrl(info.apkUrl)
            } else {
                "AutoSlide-v${info.versionName}.apk"
            }
        }
        val req = buildDownloadRequest(ctx, info.apkUrl, fileName, info.versionName)
        val id = dm.enqueue(req)
        Prefs.setPendingUpdateId(ctx, id)
        Prefs.setPendingUpdateFallback(
            ctx,
            url = info.fallbackApkUrl.orEmpty(),
            source = info.fallbackSource.orEmpty(),
            name = info.fallbackApkName.orEmpty(),
            versionName = info.fallbackVersionName.orEmpty(),
        )
        Prefs.setPreferredUpdateSource(ctx, info.source)
        return id
    }

    /**
     * 主下载源失败时切换备用源重新入队；返回新任务 ID 与源名称。
     * 没有备用源或入队异常时返回 null，由调用方清理待处理状态并提示失败。
     */
    fun retryWithFallback(ctx: Context): RetryResult? {
        val url = Prefs.pendingUpdateFallbackUrl(ctx)
        if (url.isBlank()) return null
        val source = Prefs.pendingUpdateFallbackSource(ctx).ifBlank { "备用源" }
        val name = Prefs.pendingUpdateFallbackName(ctx).ifBlank { apkFileNameFromUrl(url) }
        val versionName = Prefs.pendingUpdateFallbackVersionName(ctx)
        Prefs.clearPendingUpdateFallback(ctx)

        val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager ?: return null
        val oldId = Prefs.pendingUpdateId(ctx)
        if (oldId >= 0) runCatching { dm.remove(oldId) }
        return try {
            val req = buildDownloadRequest(ctx, url, name, versionName)
            val id = dm.enqueue(req)
            Prefs.setPendingUpdateId(ctx, id)
            Prefs.setPreferredUpdateSource(ctx, source)
            Log.i(TAG, "主下载源失败，已切换到备用源 $source 重试，task=$id")
            RetryResult(id, source)
        } catch (t: Throwable) {
            Log.w(TAG, "备用源下载入队失败", t)
            null
        }
    }

    data class DownloadProgress(
        val status: Int,
        val downloaded: Long,
        val total: Long,
    )

    /** 查询下载状态与进度；找不到任务时返回 null。 */
    fun queryDownload(ctx: Context, id: Long): DownloadProgress? {
        if (id < 0) return null
        val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager ?: return null
        val cursor = dm.query(DownloadManager.Query().setFilterById(id)) ?: return null
        return cursor.use {
            if (!it.moveToFirst()) return null
            val status = it.getInt(it.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
            val downloaded = it.getLong(
                it.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR),
            ).coerceAtLeast(0L)
            val total = it.getLong(
                it.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES),
            )
            DownloadProgress(status, downloaded, total)
        }
    }

    /** 查询下载状态：SUCCESS / FAILED / PENDING / RUNNING / PAUSED / 或 -1（未找到） */
    fun downloadStatus(ctx: Context, id: Long): Int = queryDownload(ctx, id)?.status ?: -1

    /** 取消下载并清除待处理任务与备用源信息。 */
    fun cancelDownload(ctx: Context, id: Long) {
        if (id >= 0) {
            runCatching {
                val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
                dm.remove(id)
            }
        }
        clearPending(ctx)
    }

    /** 调起系统安装器；DownloadManager 提供的 content:// URI 已带临时读取授权。 */
    fun installDownloaded(ctx: Context, id: Long): Boolean {
        if (id < 0) return false
        val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager ?: return false
        val uri = dm.getUriForDownloadedFile(id) ?: return false
        val mime = "application/vnd.android.package-archive"
        // 新系统优先 ACTION_VIEW，旧接口 ACTION_INSTALL_PACKAGE 作为兜底
        val intents = listOf(
            Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime),
            Intent(Intent.ACTION_INSTALL_PACKAGE).setDataAndType(uri, mime),
        )
        for (intent in intents) {
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                ctx.startActivity(intent)
                return true
            } catch (_: Throwable) {
            }
        }
        return false
    }

    fun clearPending(ctx: Context) {
        Prefs.setPendingUpdateId(ctx, -1L)
        Prefs.clearPendingUpdateFallback(ctx)
    }

    fun formatSize(bytes: Long): String = when {
        bytes >= 1024L * 1024L -> String.format("%.1f MB", bytes / 1024.0 / 1024.0)
        bytes >= 1024L -> String.format("%d KB", bytes / 1024L)
        bytes > 0 -> String.format("%d B", bytes)
        else -> "-"
    }

    fun formatSpeed(bytesPerSec: Long): String = formatSize(bytesPerSec) + "/s"

    /** 点号分段按数字比较，例如 1.0.10 > 1.0.7 */
    internal fun compareVersionNames(a: String, b: String): Int {
        val pa = a.split('.').map { it.toIntOrNull() ?: 0 }
        val pb = b.split('.').map { it.toIntOrNull() ?: 0 }
        val n = maxOf(pa.size, pb.size)
        for (i in 0 until n) {
            val x = pa.getOrElse(i) { 0 }
            val y = pb.getOrElse(i) { 0 }
            if (x != y) return x.compareTo(y)
        }
        return 0
    }
}
