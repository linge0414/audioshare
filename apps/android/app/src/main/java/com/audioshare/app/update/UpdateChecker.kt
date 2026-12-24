package com.audioshare.app.update

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

const val DEFAULT_UPDATE_URL = "https://api.github.com/repos/linge0414/audioshare/releases/latest"

data class UpdateInfo(
    val latestVersion: String,
    val releaseName: String,
    val notes: String,
    val htmlUrl: String,
    val apkDownloadUrl: String?,
)

sealed class UpdateCheckResult {
    data class Available(val info: UpdateInfo) : UpdateCheckResult()
    data class UpToDate(val currentVersion: String) : UpdateCheckResult()
    data class Error(val message: String) : UpdateCheckResult()
}

object UpdateChecker {
    private val client = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()

    fun compareSemver(a: String, b: String): Int {
        val pa = a.trim().removePrefix("v").removePrefix("V")
            .substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
        val pb = b.trim().removePrefix("v").removePrefix("V")
            .substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
        val maxLen = maxOf(pa.size, pb.size)
        for (i in 0 until maxLen) {
            val va = pa.getOrElse(i) { 0 }
            val vb = pb.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }

    suspend fun check(
        currentVersion: String,
        endpointUrl: String = DEFAULT_UPDATE_URL,
    ): UpdateCheckResult = withContext(Dispatchers.IO) {
        val url = endpointUrl.trim().ifEmpty { DEFAULT_UPDATE_URL }
        try {
            val req = Request.Builder()
                .url(url)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "AudioShare-Android/$currentVersion")
                .build()
            client.newCall(req).execute().use { resp ->
                if (resp.code == 404) {
                    return@withContext UpdateCheckResult.Error(
                        "未找到 Release（HTTP 404：若仓库为私有，请转为公开或在设置中填写自定义更新地址）"
                    )
                }
                if (!resp.isSuccessful) {
                    return@withContext UpdateCheckResult.Error("检查失败 (HTTP ${resp.code})")
                }
                val body = resp.body?.string().orEmpty()
                if (body.isBlank()) {
                    return@withContext UpdateCheckResult.Error("更新响应为空")
                }
                val json = JSONObject(body)
                val rawTag = json.optString("tag_name")
                    .ifBlank { json.optString("version") }
                    .trim()
                if (rawTag.isBlank()) {
                    return@withContext UpdateCheckResult.Error("响应缺少版本号字段")
                }
                val latest = rawTag.removePrefix("v").removePrefix("V")
                if (compareSemver(latest, currentVersion) <= 0) {
                    return@withContext UpdateCheckResult.UpToDate(currentVersion)
                }

                var apkUrl: String? = json.optString("apk_url").takeIf { it.isNotBlank() }
                val assets = json.optJSONArray("assets")
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val asset = assets.optJSONObject(i) ?: continue
                        val name = asset.optString("name").lowercase()
                        if (name.endsWith(".apk")) {
                            apkUrl = asset.optString("browser_download_url").takeIf { it.isNotBlank() }
                            break
                        }
                    }
                }

                UpdateCheckResult.Available(
                    UpdateInfo(
                        latestVersion = latest,
                        releaseName = json.optString("name").ifBlank { "v$latest" },
                        notes = json.optString("body").ifBlank { json.optString("notes") }.trim(),
                        htmlUrl = json.optString("html_url")
                            .ifBlank { "https://github.com/linge0414/audioshare/releases" },
                        apkDownloadUrl = apkUrl,
                    )
                )
            }
        } catch (e: Exception) {
            UpdateCheckResult.Error(e.message ?: e.javaClass.simpleName)
        }
    }
}
