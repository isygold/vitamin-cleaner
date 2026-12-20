package com.isygold.vitamincleaner

import android.app.Application
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

data class ReleaseInfo(
    val tag: String,
    val version: String,
    val notes: String,
    val apkUrl: String,
    val apkName: String,
    val sha256Url: String,
)

internal fun parseSha256(text: String): String =
    text.trim()
        .substringBefore(' ')
        .substringBefore('\t')
        .substringBefore('\n')
        .trim()
        .lowercase()

internal fun isNewerVersion(latestTag: String, currentVersion: String): Boolean =
    compareVersions(latestTag, currentVersion) > 0

internal fun compareVersions(latestTag: String, currentVersion: String): Int {
    val latest = parseVersion(latestTag)
    val current = parseVersion(currentVersion)
    for (i in 0 until maxOf(latest.size, current.size)) {
        val a = latest.getOrElse(i) { 0 }
        val b = current.getOrElse(i) { 0 }
        if (a != b) return a.compareTo(b)
    }
    return 0
}

private fun parseVersion(value: String): List<Int> =
    value.trim()
        .removePrefix("v")
        .removePrefix("V")
        .substringBefore('-')
        .split('.')
        .map { it.toIntOrNull() ?: 0 }

class UpdateViewModel(app: Application) : AndroidViewModel(app) {

    enum class Stage { Idle, Checking, Available, UpToDate, Downloading, Downloaded, Error }

    data class State(
        val stage: Stage = Stage.Idle,
        val currentVersion: String = "",
        val release: ReleaseInfo? = null,
        val downloadedBytes: Long = 0L,
        val totalBytes: Long? = null,
        val downloadedFile: File? = null,
        val error: String? = null,
        val message: String? = null,
        val installRequestId: Long = 0L,
    )

    private val _state = MutableStateFlow(State(currentVersion = appVersion(app)))
    val state: StateFlow<State> = _state.asStateFlow()

    private var job: Job? = null
    private var installRequestCounter = 0L
    private var checkedOnLaunch = false

    fun checkForUpdates(silent: Boolean = false) {
        if (job?.isActive == true) return
        if (silent && checkedOnLaunch) return
        checkedOnLaunch = true

        val current = _state.value
        _state.value = current.copy(
            stage = Stage.Checking,
            release = null,
            downloadedBytes = 0L,
            totalBytes = null,
            downloadedFile = null,
            error = null,
            message = null,
        )
        job = viewModelScope.launch {
            try {
                val release = withContext(Dispatchers.IO) { fetchLatestRelease() }
                if (isNewerVersion(release.tag, current.currentVersion)) {
                    _state.value = _state.value.copy(
                        stage = Stage.Available,
                        release = release,
                        error = null,
                        message = null,
                    )
                } else {
                    _state.value = _state.value.copy(
                        stage = Stage.UpToDate,
                        release = null,
                        error = null,
                        message = null,
                    )
                }
            } catch (e: Exception) {
                _state.value = if (silent) {
                    _state.value.copy(stage = Stage.Idle, error = null, message = null)
                } else {
                    _state.value.copy(
                        stage = Stage.Error,
                        error = e.message ?: e.javaClass.simpleName,
                    )
                }
            }
        }
    }

    fun downloadUpdate() {
        if (job?.isActive == true) return
        val release = _state.value.release ?: return
        job = viewModelScope.launch {
            _state.value = _state.value.copy(
                stage = Stage.Downloading,
                downloadedBytes = 0,
                totalBytes = null,
                downloadedFile = null,
                error = null,
                message = null,
            )
            try {
                val file = withContext(Dispatchers.IO) { downloadApk(release) }
                _state.value = _state.value.copy(
                    stage = Stage.Downloaded,
                    downloadedBytes = file.length(),
                    totalBytes = file.length(),
                    downloadedFile = file,
                    error = null,
                    message = null,
                    installRequestId = ++installRequestCounter,
                )
            } catch (e: Exception) {
                _state.value = _state.value.copy(
                    stage = Stage.Available,
                    error = "Could not download update: " +
                        (e.message ?: e.javaClass.simpleName),
                )
            }
        }
    }

    fun requestInstall() {
        val current = _state.value
        val file = current.downloadedFile
        if (current.stage != Stage.Downloaded || file == null || !file.isFile) return
        _state.value = current.copy(
            installRequestId = ++installRequestCounter,
            message = null,
            error = null,
        )
    }

    fun onInstallPermissionNeeded() {
        _state.value = _state.value.copy(
            message = "Allow installs from this app in Settings, then tap Install update.",
        )
    }

    fun onInstallFailed(reason: String) {
        _state.value = _state.value.copy(
            message = "Could not open the package installer: $reason",
        )
    }

    private fun appVersion(app: Application): String = runCatching {
        app.packageManager.getPackageInfo(app.packageName, 0).versionName ?: "0"
    }.getOrDefault("0")

    private fun fetchLatestRelease(): ReleaseInfo {
        val conn = openGitHub(LATEST_RELEASE_URL, "application/vnd.github+json")
        try {
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val root = JSONObject(body)
            val tag = root.optString("tag_name").trim()
            if (tag.isEmpty()) throw IllegalStateException("latest release has no tag")
            val notes = root.optString("body").trim()
            val assets = root.optJSONArray("assets") ?: JSONArray()
            var apkName: String? = null
            var apkUrl: String? = null
            var fallbackName: String? = null
            var fallbackUrl: String? = null
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name")
                val url = asset.optString("browser_download_url")
                if (!name.endsWith(".apk", ignoreCase = true) || url.isBlank()) continue
                if (name.startsWith("vitamin-cleaner-", ignoreCase = true)) {
                    if (apkName == null) {
                        apkName = name
                        apkUrl = url
                    }
                } else if (fallbackName == null) {
                    fallbackName = name
                    fallbackUrl = url
                }
            }
            val selectedName = apkName ?: fallbackName
            val selectedUrl = apkUrl ?: fallbackUrl
            if (selectedName == null || selectedUrl == null) {
                throw IllegalStateException("latest release has no APK asset")
            }
            var shaUrl: String? = null
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name")
                if (name == "$selectedName.sha256" ||
                    (name.startsWith(selectedName) && name.endsWith(".sha256"))
                ) {
                    val url = asset.optString("browser_download_url")
                    if (url.isNotBlank()) {
                        shaUrl = url
                        break
                    }
                }
            }
            val selectedShaUrl = shaUrl
                ?: throw IllegalStateException("latest release has no SHA-256 checksum asset")
            return ReleaseInfo(
                tag = tag,
                version = tag.removePrefix("v").removePrefix("V"),
                notes = notes,
                apkUrl = selectedUrl,
                apkName = selectedName,
                sha256Url = selectedShaUrl,
            )
        } finally {
            conn.disconnect()
        }
    }

    private fun downloadApk(release: ReleaseInfo): File {
        val app = getApplication<Application>()
        val dir = File(app.cacheDir, "updates").apply { mkdirs() }
        val safeVersion = release.version.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val dest = File(dir, "vitamin-cleaner-$safeVersion.apk")
        val tmp = File(dir, "vitamin-cleaner-$safeVersion.apk.part")
        tmp.delete()

        val conn = openGitHub(release.apkUrl, "application/octet-stream")
        try {
            val total = conn.contentLengthLong.takeIf { it > 0 }
            _state.value = _state.value.copy(totalBytes = total)
            var done = 0L
            var lastPublish = 0L
            conn.inputStream.use { ins ->
                tmp.outputStream().buffered(1 shl 16).use { out ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastPublish >= 200) {
                            lastPublish = now
                            _state.value = _state.value.copy(downloadedBytes = done)
                        }
                    }
                }
            }
            _state.value = _state.value.copy(downloadedBytes = done)
            if (total != null && done != total) {
                throw IllegalStateException("download ended early ($done of $total bytes)")
            }
            val expected = fetchSha256(release.sha256Url)
            if (expected.length != 64 || expected.any { it !in '0'..'9' && it !in 'a'..'f' }) {
                throw IllegalStateException("release SHA-256 asset is malformed")
            }
            val actual = sha256(tmp)
            if (!actual.equals(expected, ignoreCase = true)) {
                throw IllegalStateException("downloaded APK failed SHA-256 verification")
            }
            validateDownloadedApk(tmp)
            dest.delete()
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
            return dest
        } catch (e: Exception) {
            tmp.delete()
            throw e
        } finally {
            conn.disconnect()
        }
    }

    private fun validateDownloadedApk(file: File) {
        val app = getApplication<Application>()
        val archive = app.packageManager.getPackageArchiveInfo(file.absolutePath, 0)
            ?: throw IllegalStateException("downloaded file is not a valid APK")
        if (archive.packageName != app.packageName) {
            throw IllegalStateException("downloaded APK is for another app")
        }
        val installed = runCatching {
            app.packageManager.getPackageInfo(app.packageName, 0)
        }.getOrNull()
        if (installed != null && archive.longVersionCode <= installed.longVersionCode) {
            throw IllegalStateException("downloaded APK is not newer than the installed app")
        }
    }

    private fun fetchSha256(url: String): String {
        val conn = openGitHub(url, "text/plain")
        try {
            val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            return parseSha256(text)
        } finally {
            conn.disconnect()
        }
    }

    private fun openGitHub(urlText: String, accept: String): HttpURLConnection {
        var current = URL(urlText)
        repeat(5) {
            val conn = (current.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = false
                connectTimeout = 20_000
                readTimeout = 30_000
                setRequestProperty("User-Agent", "VitaminCleaner/${_state.value.currentVersion}")
                setRequestProperty("Accept", accept)
                setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) {
                    throw IllegalStateException("GitHub redirect had no location")
                }
                current = URL(current, location)
            } else {
                if (code !in 200..299) {
                    conn.disconnect()
                    throw IllegalStateException("GitHub returned HTTP $code")
                }
                return conn
            }
        }
        throw IllegalStateException("too many redirects from GitHub")
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered(1 shl 20).use { ins ->
            val buf = ByteArray(256 * 1024)
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val LATEST_RELEASE_URL =
            "https://api.github.com/repos/isygold/vitamin-cleaner/releases/latest"
    }
}
