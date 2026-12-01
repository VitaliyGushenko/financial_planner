package by.finplanner.companion

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import org.json.JSONArray
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Обновление приложения через GitHub Releases.
 *
 * Полностью «тихую» установку Android обычным приложениям не разрешает:
 * система всё равно покажет окно подтверждения. Но APK скачивается сам,
 * а «Обновить» ставит новую версию поверх старой — данные и вход сохраняются,
 * потому что все сборки подписаны одним ключом (keystore/companion.jks).
 */
class Updater(private val activity: Activity, private val prefs: Prefs) {

    data class Release(
        val version: String,
        val apkUrl: String,
        val apkName: String,
        val apkSize: Long,
    )

    private data class HttpResult(val code: Int, val body: String)

    /** Причина последней неудачи — показывается в интерфейсе вместо общего текста. */
    var lastError: String? = null
        private set

    /** Версия установленного приложения, например «1.2». */
    @Suppress("DEPRECATION")
    fun currentVersion(): String {
        return try {
            activity.packageManager.getPackageInfo(activity.packageName, 0).versionName ?: "0"
        } catch (error: Exception) {
            "0"
        }
    }

    /** Последний релиз `companion-*` на GitHub или null, если сети или релиза нет. */
    fun latest(): Release? {
        lastError = null
        fetchFromApi()?.let { return it }
        // API GitHub может быть недоступен или упереться в лимит запросов с общего IP.
        // Лента релизов на github.com отдаётся без авторизации и лимитов.
        fetchFromFeed()?.let { return it }
        return null
    }

    private fun fetchFromApi(): Release? {
        val response = request(
            RELEASES_URL,
            mapOf(
                "Accept" to "application/vnd.github+json",
                "User-Agent" to USER_AGENT,
            ),
        )
        if (response == null) {
            lastError = "нет связи с api.github.com"
            return null
        }
        if (response.code != 200) {
            lastError = "api.github.com ответил HTTP ${response.code}"
            return null
        }
        val releases = try {
            JSONArray(response.body)
        } catch (error: Exception) {
            lastError = "не удалось разобрать ответ GitHub"
            return null
        }
        // GitHub отдаёт релизы не по дате публикации: 1.9 может стоять выше 1.10.
        // Поэтому выбираем релиз с максимальной версией, а не первый в списке.
        var best: Release? = null
        for (index in 0 until releases.length()) {
            val release = releases.optJSONObject(index) ?: continue
            if (release.optBoolean("draft")) {
                continue
            }
            val tag = release.optString("tag_name")
            if (!tag.startsWith(TAG_PREFIX)) {
                continue
            }
            val version = tag.removePrefix(TAG_PREFIX)
            val current = best
            if (current != null && compareVersions(version, current.version) <= 0) {
                continue
            }
            val assets = release.optJSONArray("assets") ?: continue
            for (assetIndex in 0 until assets.length()) {
                val asset = assets.optJSONObject(assetIndex) ?: continue
                val name = asset.optString("name")
                if (name.endsWith(".apk", ignoreCase = true)) {
                    best = Release(
                        version = version,
                        apkUrl = asset.optString("browser_download_url"),
                        apkName = name,
                        apkSize = asset.optLong("size"),
                    )
                    break
                }
            }
        }
        if (best == null) {
            lastError = "в ответе GitHub нет APK companion"
        }
        return best
    }

    private fun fetchFromFeed(): Release? {
        val response = request(FEED_URL, mapOf("User-Agent" to USER_AGENT))
        if (response == null) {
            lastError = listOfNotNull(lastError, "нет связи с github.com").joinToString("; ")
            return null
        }
        if (response.code != 200) {
            lastError = listOfNotNull(lastError, "github.com ответил HTTP ${response.code}")
                .joinToString("; ")
            return null
        }
        val tags = TAG_REGEX.findAll(response.body)
            .map { it.groupValues[1] }
            .distinct()
            .toList()
        val latestTag = tags.maxWithOrNull(
            Comparator { a, b ->
                compareVersions(a.removePrefix(TAG_PREFIX), b.removePrefix(TAG_PREFIX))
            }
        )
        if (latestTag == null) {
            lastError = listOfNotNull(lastError, "в ленте GitHub нет релизов companion")
                .joinToString("; ")
            return null
        }
        val version = latestTag.removePrefix(TAG_PREFIX)
        // Имя APK в релизах формируется workflow по шаблону.
        return Release(
            version = version,
            apkUrl = "https://github.com/$REPO/releases/download/$latestTag/" +
                "financial-planner-companion-$version.apk",
            apkName = "financial-planner-companion-$version.apk",
            apkSize = 0L,
        )
    }

    /** Возвращает релиз, только если он новее установленного. */
    fun newer(release: Release?): Release? {
        if (release == null) {
            return null
        }
        return if (compareVersions(release.version, currentVersion()) > 0) release else null
    }

    /** Проверять автоматически при запуске, но не чаще раза в 6 часов. */
    fun shouldAutoCheck(): Boolean {
        return System.currentTimeMillis() - prefs.lastUpdateCheck > CHECK_INTERVAL
    }

    fun markChecked() {
        prefs.lastUpdateCheck = System.currentTimeMillis()
    }

    /**
     * Скачивает APK в кэш и возвращает файл.
     * onProgress получает 0..100; если размер неизвестен, прогресс не вызывается.
     */
    fun download(release: Release, onProgress: (Int) -> Unit): File {
        val dir = File(activity.cacheDir, "updates").apply { mkdirs() }
        // Прошлые загрузки удаляем, чтобы не копить мегабайты в кэше.
        dir.listFiles()?.forEach { it.delete() }
        val target = File(dir, release.apkName.ifBlank { "companion.apk" })

        val connection = URL(release.apkUrl).openConnection() as HttpURLConnection
        return try {
            connection.instanceFollowRedirects = true
            connection.connectTimeout = 20_000
            connection.readTimeout = 60_000
            connection.setRequestProperty("User-Agent", "financial-planner-companion")
            val code = connection.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("сервер вернул $code")
            }
            val total = connection.contentLengthLong.takeIf { it > 0 } ?: release.apkSize
            var copied = 0L
            connection.inputStream.use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) {
                            break
                        }
                        output.write(buffer, 0, read)
                        copied += read
                        if (total > 0) {
                            onProgress((copied * 100 / total).toInt().coerceIn(0, 100))
                        }
                    }
                }
            }
            // Защита от случая, когда вместо APK пришла HTML-страница.
            if (target.length() < 10_000) {
                throw IllegalStateException("файл слишком мал — похоже, скачалась страница вместо APK")
            }
            target
        } finally {
            connection.disconnect()
        }
    }

    fun canInstall(): Boolean = activity.packageManager.canRequestPackageInstalls()

    /** Системный экран «Разрешить установку из этого источника». */
    fun openInstallPermission() {
        try {
            activity.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
                    .setData(Uri.parse("package:${activity.packageName}")),
            )
        } catch (error: Exception) {
            activity.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS))
        }
    }

    /** Передаёт скачанный APK системному установщику. */
    fun install(file: File) {
        val uri = Uri.parse("content://${ApkProvider.AUTHORITY}/${Uri.encode(file.name)}")
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, APK_MIME)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        activity.startActivity(intent)
    }

    private fun request(url: String, headers: Map<String, String>): HttpResult? {
        return try {
            val connection = URL(url).openConnection() as HttpURLConnection
            try {
                connection.requestMethod = "GET"
                connection.connectTimeout = 15_000
                connection.readTimeout = 20_000
                headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
                val code = connection.responseCode
                val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                HttpResult(code, stream?.bufferedReader()?.use { it.readText() }.orEmpty())
            } finally {
                connection.disconnect()
            }
        } catch (error: Exception) {
            null
        }
    }

    companion object {
        private const val REPO = "VitaliyGushenko/financial_planner"
        private const val TAG_PREFIX = "companion-v"
        private const val USER_AGENT = "financial-planner-companion"
        private const val RELEASES_URL = "https://api.github.com/repos/$REPO/releases?per_page=20"
        private const val FEED_URL = "https://github.com/$REPO/releases.atom"
        private val TAG_REGEX = Regex("""releases/tag/(companion-v[0-9][0-9.]*)""")
        private const val APK_MIME = "application/vnd.android.package-archive"
        private const val CHECK_INTERVAL = 6 * 60 * 60 * 1000L

        /** Числовое сравнение версий: «1.10» новее «1.9». Возвращает 1, 0 или -1. */
        fun compareVersions(a: String, b: String): Int {
            val left = a.split('.', '-', '+').map { it.toIntOrNull() ?: 0 }
            val right = b.split('.', '-', '+').map { it.toIntOrNull() ?: 0 }
            for (index in 0 until maxOf(left.size, right.size)) {
                val diff = left.getOrElse(index) { 0 } - right.getOrElse(index) { 0 }
                if (diff != 0) {
                    return if (diff > 0) 1 else -1
                }
            }
            return 0
        }
    }
}
