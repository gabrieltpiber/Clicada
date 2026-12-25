package com.camapp.probe

import android.Manifest
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.content.res.XmlResourceParser
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.xmlpull.v1.XmlPullParser

private const val ANDROID = "http://schemas.android.com/apk/res/android"

/** What the installed app may do and give away, including whatever its libraries have added to the manifest. */
class ManifestPrivacyTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun asksForNothingButTheCamera() {
        val installed = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS)
        // AndroidX keeps other apps away from receivers with a permission that only this app can hold.
        val ownReceivers = "${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
        val allowed = setOf(Manifest.permission.CAMERA, ownReceivers)
        assertEquals(allowed, installed.requestedPermissions.orEmpty().toSet())
        // Android 15 leaves out permissions that maxSdkVersion keeps from this phone, though older ones would grant
        // them. The manifest has them all, under uses-permission, uses-permission-sdk-23 and uses-permission-sdk-m.
        val declared = manifest { if (name.startsWith("uses-permission")) getAttributeValue(ANDROID, "name") else null }
        assertEquals(allowed, declared.toSet())
        assertEquals(
            listOf(Triple(ownReceivers, PermissionInfo.PROTECTION_SIGNATURE, 0)),
            installed.permissions.orEmpty().map { Triple(it.name, it.protection, it.protectionFlags) },
        )
    }

    /** All that Android 10 and 11 go by. Later versions may still transfer the app to another phone. */
    @Test fun allowsNoBackup() {
        assertEquals(0, app.applicationInfo.flags and ApplicationInfo.FLAG_ALLOW_BACKUP)
        assertFalse(application { getAttributeBooleanValue(ANDROID, "fullBackupContent", true) })
    }

    /** Android 12 and later go by these rules, but they are in the app, and can be checked, on any version. */
    @Test fun leavesAllStorageOutOfBackupsAndTransfers() {
        val storage = listOf("root", "file", "database", "sharedpref")
        val domains = storage + storage.map { "device_$it" } + "external"
        val sections = listOf("cloud-backup", "device-transfer").map { "data-extraction-rules/$it" }
        val rules = application { getAttributeResourceValue(ANDROID, "dataExtractionRules", 0) }
        assertNotEquals("The manifest has no extraction rules.", 0, rules)
        // These are all the tags there may be, once each. Another section would allow another kind of transfer.
        assertEquals(
            (sections + "data-extraction-rules" +
                sections.flatMap { section -> domains.map { "$section/exclude domain=$it path=." } }).sorted(),
            outline(app.resources.getXml(rules)).sorted(),
        )
    }

    /** Every tag, as its path from the root followed by all its attributes. */
    private fun outline(xml: XmlResourceParser): List<String> {
        var path = emptyList<String>()
        return xml.tags {
            path = path.take(depth - 1) + name
            val attributes = (0 until attributeCount)
                .map { "${getAttributeNamespace(it)}${getAttributeName(it)}=${getAttributeValue(it)}" }
            (listOf(path.joinToString("/")) + attributes.sorted()).joinToString(" ")
        }
    }

    private fun <T : Any> application(read: XmlResourceParser.() -> T): T =
        manifest { if (name == "application") read() else null }.single()

    /** Reads the tags of the installed manifest, for what Android's public API leaves out. */
    private fun <T : Any> manifest(read: XmlResourceParser.() -> T?): List<T> =
        app.assets.openXmlResourceParser("AndroidManifest.xml").tags {
            if (name == "manifest") assertEquals(app.packageName, getAttributeValue(null, "package"))
            read()
        }

    /** What [read] makes of each tag, without those it gives null for. */
    private fun <T : Any> XmlResourceParser.tags(read: XmlResourceParser.() -> T?): List<T> = use {
        generateSequence { next() }
            .takeWhile { it != XmlPullParser.END_DOCUMENT }
            .filter { it == XmlPullParser.START_TAG }
            .mapNotNull { read() }
            .toList()
    }
}
