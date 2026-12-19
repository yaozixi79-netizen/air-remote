package com.airremote.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class ReleaseInfo(
    val tagName: String,
    val version: String,
    val notes: String,
    val apkDownloadUrl: String?,
    val htmlUrl: String,
)

object UpdateChecker {
    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    fun normalizeVersion(raw: String): String =
        raw.trim().removePrefix("v").removePrefix("V").substringBefore("-")

    fun isNewerVersion(remoteRaw: String, currentRaw: String): Boolean {
        val remoteParts = normalizeVersion(remoteRaw).split(".").map { it.toIntOrNull() ?: 0 }
        val currentParts = normalizeVersion(currentRaw).split(".").map { it.toIntOrNull() ?: 0 }
        val maxLen = maxOf(remoteParts.size, currentParts.size)
        for (i in 0 until maxLen) {
            val r = remoteParts.getOrElse(i) { 0 }
            val c = currentParts.getOrElse(i) { 0 }
            if (r != c) return r > c
        }
        return false
    }

    fun parseLatestReleaseJson(rawJson: String): ReleaseInfo? {
        return try {
            val obj = JSONObject(rawJson)
            val tag = obj.optString("tag_name").trim()
            if (tag.isEmpty()) return null
            val htmlUrl = obj.optString("html_url").trim()
            val notes = obj.optString("body").trim()
            var apkUrl: String? = null
            val assets = obj.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    val name = asset.optString("name")
                    if (name.endsWith(".apk", ignoreCase = true)) {
                        apkUrl = asset.optString("browser_download_url").ifBlank { null }
                        if (apkUrl != null) break
                    }
                }
            }
            ReleaseInfo(
                tagName = tag,
                version = normalizeVersion(tag),
                notes = notes,
                apkDownloadUrl = apkUrl,
                htmlUrl = htmlUrl,
            )
        } catch (_: Exception) {
            null
        }
    }

    suspend fun fetchLatestRelease(
        repo: String,
        githubToken: String? = null,
    ): Result<ReleaseInfo> = withContext(Dispatchers.IO) {
        try {
            val url = "https://api.github.com/repos/$repo/releases/latest"
            val builder = Request.Builder()
                .url(url)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "AirRemote-Android")
            if (!githubToken.isNullOrBlank()) {
                builder.header("Authorization", "Bearer ${githubToken.trim()}")
            }
            client.newCall(builder.build()).execute().use { resp ->
                if (resp.code == 404) {
                    return@withContext Result.failure(
                        IllegalStateException("未找到可访问的 Release（若仓库为 Private，请设为 Public 或填写下方 GitHub Token）")
                    )
                }
                if (resp.code == 401 || resp.code == 403) {
                    return@withContext Result.failure(
                        IllegalStateException("GitHub 访问受限（HTTP ${resp.code}），请稍后重试或检查 Token")
                    )
                }
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(
                        IllegalStateException("检查更新失败（HTTP ${resp.code}）")
                    )
                }
                val body = resp.body?.string().orEmpty()
                val info = parseLatestReleaseJson(body)
                    ?: return@withContext Result.failure(IllegalStateException("版本信息解析失败"))
                Result.success(info)
            }
        } catch (e: Exception) {
            Result.failure(IllegalStateException("无法连接 GitHub，请检查网络：${e.localizedMessage ?: "网络超时"}"))
        }
    }
}
