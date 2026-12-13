package com.tsd.czsetcollector

import org.junit.Assert.*
import org.junit.Test

class AndroidUpdatesTests {
    private val safe = "com.tsd.czsetcollector.safe"
    private val pilot = "com.tsd.czsetcollector.pilot"

    private fun release(version: String, prerelease: Boolean = false, complete: Boolean = true) = """
        {"tag_name":"v$version-safe","draft":false,"prerelease":$prerelease,"assets":[
          {"name":"CHZ-$version-safe.apk","state":"uploaded"},
          {"name":"CHZ-$version-pilot-update.apk","state":"uploaded"},
          {"name":"release-manifest.json","state":"${if (complete) "uploaded" else "new"}"}
        ]}
    """.trimIndent()

    @Test fun selectsOnlyCompleteStableReleasesForTheInstalledPackage() {
        val list = listOf(
            release("1.3.9"),
            release("1.3.17"),
            release("1.4.0", prerelease = true),
            release("1.5.0", complete = false),
            """{"tag_name":"ios-v9.0.0","draft":false,"prerelease":false,"assets":[]}"""
        ).joinToString(",", "[", "]")
        assertEquals("CHZ-1.3.17-safe.apk", AndroidUpdates.available(list, "1.3.16", safe)?.apk)
        assertEquals("CHZ-1.3.17-pilot-update.apk", AndroidUpdates.available(list, "1.3.16", pilot)?.apk)
        assertNull(AndroidUpdates.available(list, "1.3.17", safe))
        assertNull(AndroidUpdates.available(list, "1.3.18", safe))
        assertFalse(AndroidUpdates.supported("com.tsd.czsetcollector.dev"))
    }

    @Test fun requiresTheInstalledSignerAndMatchingPackageInTheReleaseManifest() {
        val signer = "a".repeat(64)
        val checksum = "b".repeat(64)
        val update = AndroidRelease("1.3.17", "CHZ-1.3.17-safe.apk")
        val json = """
            {"format":"cz-apk-release","version":1,"apks":[{
              "file":"CHZ-1.3.17-safe.apk","applicationId":"$safe","versionCode":25,
              "versionName":"1.3.17","sha256":"$checksum","signerSha256":"$signer","signatureVerified":true
            }]}
        """.trimIndent()
        assertEquals(AndroidUpdates.ApkIdentity(25, checksum), AndroidUpdates.manifest(json, update, safe, signer))
        assertThrows(IllegalArgumentException::class.java) { AndroidUpdates.manifest(json, update, safe, "c".repeat(64)) }
        assertThrows(IllegalStateException::class.java) { AndroidUpdates.manifest(json, update, pilot, signer) }
    }
}
