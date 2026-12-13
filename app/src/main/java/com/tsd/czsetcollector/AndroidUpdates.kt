package com.tsd.czsetcollector

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import com.google.gson.JsonParser
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

internal data class AndroidRelease(val version: String, val apk: String) {
    val downloadBase = "https://github.com/iccentre2-byte/scan_chz/releases/download/v$version-safe"
}

internal data class VerifiedUpdate(val file: File, val versionName: String, val versionCode: Long)

internal object AndroidUpdates {
    private const val API = "https://api.github.com/repos/iccentre2-byte/scan_chz/releases?per_page=100"
    private const val MANIFEST = "release-manifest.json"
    private const val MAX_METADATA = 4 * 1024 * 1024L
    private const val MAX_APK = 64 * 1024 * 1024L
    private val versionPattern = Regex("""(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)""")
    private val digestPattern = Regex("[0-9a-f]{64}")
    private val client = OkHttpClient.Builder()
        .followSslRedirects(false)
        .callTimeout(120, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

    fun supported(packageName: String) = apkSuffix(packageName) != null

    private fun apkSuffix(packageName: String) = when (packageName) {
        "com.tsd.czsetcollector.safe" -> "safe"
        "com.tsd.czsetcollector.pilot" -> "pilot-update"
        else -> null
    }

    private fun version(text: String): List<Int>? {
        val parts = versionPattern.matchEntire(text)?.groupValues?.drop(1) ?: return null
        return parts.map { it.toIntOrNull() ?: return null }
    }

    fun available(metadata: String, installedVersion: String, packageName: String): AndroidRelease? {
        val suffix = apkSuffix(packageName) ?: error("Для этого пакета нет обновлений на GitHub.")
        val installed = version(installedVersion) ?: error("Не удалось прочитать версию приложения.")
        val releases = JsonParser.parseString(metadata).asJsonArray.mapNotNull { element ->
            val release = element.asJsonObject
            if (release["prerelease"].asBoolean || release["draft"].asBoolean) return@mapNotNull null
            val tag = release["tag_name"].asString
            if (!tag.startsWith('v') || !tag.endsWith("-safe")) return@mapNotNull null
            val name = tag.removePrefix("v").removeSuffix("-safe")
            val numbers = version(name) ?: return@mapNotNull null
            val apk = "CHZ-$name-$suffix.apk"
            val assets = release["assets"].asJsonArray.filter { it.asJsonObject["state"].asString == "uploaded" }
                .map { it.asJsonObject["name"].asString }.toSet()
            if (apk !in assets || MANIFEST !in assets) return@mapNotNull null
            numbers to AndroidRelease(name, apk)
        }.sortedWith(compareBy({ it.first[0] }, { it.first[1] }, { it.first[2] }))
        val newest = releases.lastOrNull() ?: error("На GitHub нет готового выпуска для этого пакета.")
        val difference = newest.first.zip(installed).firstOrNull { (candidate, current) -> candidate != current }
        return if (difference != null && difference.first > difference.second) newest.second else null
    }

    fun check(installedVersion: String, packageName: String) = available(readText(API), installedVersion, packageName)

    internal data class ApkIdentity(val versionCode: Long, val sha256: String)

    fun manifest(metadata: String, release: AndroidRelease, packageName: String, signer: String): ApkIdentity {
        val root = JsonParser.parseString(metadata).asJsonObject
        require(root["format"].asString == "cz-apk-release" && root["version"].asInt == 1) { "Формат выпуска неизвестен." }
        val record = root["apks"].asJsonArray.map { it.asJsonObject }.singleOrNull {
            it["applicationId"].asString == packageName && it["file"].asString == release.apk
        } ?: error("В выпуске не найден APK для установленного пакета.")
        val sha256 = record["sha256"].asString
        require(record["versionName"].asString == release.version && digestPattern.matches(sha256) &&
            record["signatureVerified"].asBoolean && record["signerSha256"].asString == signer) {
            "Манифест выпуска или подпись APK не совпали."
        }
        return ApkIdentity(record["versionCode"].asLong, sha256)
    }

    fun download(context: Context, release: AndroidRelease): VerifiedUpdate {
        val manager = context.packageManager
        val packageName = context.packageName
        val installed = installedPackage(manager, packageName)
        val certificate = installed.signers().singleOrNull() ?: error("Подпись установленного приложения не определена.")
        val identity = manifest(readText(release.downloadBase + "/" + MANIFEST), release, packageName, certificate)
        require(identity.versionCode > installed.code()) { "Выпуск не новее установленной версии." }
        val directory = File(context.cacheDir, "updates")
        require(directory.isDirectory || directory.mkdirs()) { "Не удалось создать папку обновления." }
        val apk = File.createTempFile("update-", ".apk", directory)
        try {
            val sha = MessageDigest.getInstance("SHA-256")
            withBody(release.downloadBase + "/" + release.apk, MAX_APK) { stream ->
                apk.outputStream().use { out ->
                    copyLimited(stream, MAX_APK) { bytes, size ->
                        sha.update(bytes, 0, size)
                        out.write(bytes, 0, size)
                    }
                }
            }
            require(sha.digest().hex() == identity.sha256) { "Контрольная сумма APK не совпала." }
            @Suppress("DEPRECATION")
            val archive = manager.getPackageArchiveInfo(apk.absolutePath, signingFlags())
                ?: error("Android не смог разобрать скачанный APK.")
            require(archive.packageName == packageName && archive.versionName == release.version &&
                archive.code() == identity.versionCode && archive.signers() == setOf(certificate)) {
                "Пакет, версия или подпись скачанного APK не совпали."
            }
            return VerifiedUpdate(apk, release.version, identity.versionCode)
        } catch (e: Exception) {
            apk.delete()
            throw e
        }
    }

    private fun readText(url: String): String = withBody(url, MAX_METADATA) { stream ->
        val out = java.io.ByteArrayOutputStream()
        copyLimited(stream, MAX_METADATA) { bytes, size -> out.write(bytes, 0, size) }
        out.toString(Charsets.UTF_8.name())
    }

    private fun <T> withBody(url: String, limit: Long, read: (InputStream) -> T): T {
        val request = Request.Builder().url(url).header("User-Agent", "CHZSets-Android")
            .header("Accept", if (url == API) "application/vnd.github+json" else "application/octet-stream")
            .build()
        return client.newCall(request).execute().use { response ->
            check(response.isSuccessful) { "GitHub вернул ошибку " + response.code + "." }
            val body = response.body ?: error("GitHub вернул пустой ответ.")
            require(body.contentLength() <= limit) { "Файл с GitHub слишком велик." }
            body.byteStream().use(read)
        }
    }

    private fun copyLimited(input: InputStream, maximum: Long, write: (ByteArray, Int) -> Unit) {
        val buffer = ByteArray(32 * 1024)
        var total = 0L
        while (true) {
            val count = input.read(buffer)
            if (count == -1) break
            total += count
            require(total <= maximum) { "Файл с GitHub слишком велик." }
            write(buffer, count)
        }
    }

    @Suppress("DEPRECATION")
    private fun installedPackage(manager: PackageManager, name: String) = manager.getPackageInfo(name, signingFlags())

    @Suppress("DEPRECATION")
    private fun signingFlags() = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
        else PackageManager.GET_SIGNATURES

    @Suppress("DEPRECATION")
    private fun PackageInfo.signers() = (if (Build.VERSION.SDK_INT >= 28) signingInfo?.apkContentsSigners else signatures)
        .orEmpty().map { MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).hex() }.toSet()

    @Suppress("DEPRECATION")
    private fun PackageInfo.code() = if (Build.VERSION.SDK_INT >= 28) longVersionCode else versionCode.toLong()
    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
}
