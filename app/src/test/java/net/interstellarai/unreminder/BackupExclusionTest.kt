package net.interstellarai.unreminder

import android.content.Context
import android.content.pm.ApplicationInfo
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.w3c.dom.Element
import org.xmlpull.v1.XmlPullParser
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

// The Worker token (DataStore) and location coordinates (Room) must never reach cloud backup
// or device transfer (#512). These gates are declarative, so a reverted flag, a dropped
// manifest attribute or a dropped exclude would otherwise build and lint clean.
@RunWith(RobolectricTestRunner::class)
class BackupExclusionTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val allDomains = setOf("root", "file", "database", "sharedpref", "external")

    @Test
    fun `the app opts out of backup`() {
        assertEquals(0, context.applicationInfo.flags and ApplicationInfo.FLAG_ALLOW_BACKUP)
    }

    // Robolectric leaves ApplicationInfo.dataExtractionRulesRes unset, so read the source
    // manifest: without this attribute device transfer copies everything despite allowBackup.
    @Test
    fun `the manifest applies the data extraction rules`() {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val manifest = factory.newDocumentBuilder().parse(File("src/main/AndroidManifest.xml"))
        val application = manifest.getElementsByTagName("application").item(0) as Element

        assertEquals(
            "@xml/data_extraction_rules",
            application.getAttributeNS(ANDROID_NS, "dataExtractionRules"),
        )
    }

    @Test
    fun `every domain is excluded from cloud backup and device transfer`() {
        val excludedBySection = excludedDomainsBySection()

        assertEquals(allDomains, excludedBySection["cloud-backup"])
        assertEquals(allDomains, excludedBySection["device-transfer"])
    }

    private fun excludedDomainsBySection(): Map<String, Set<String>> {
        val parser = context.resources.getXml(R.xml.data_extraction_rules)
        val result = mutableMapOf<String, MutableSet<String>>()
        var section: String? = null
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType != XmlPullParser.START_TAG) continue
            when (parser.name) {
                "cloud-backup", "device-transfer" -> section = parser.name
                "exclude" -> if (parser.getAttributeValue(null, "path") == ".") {
                    result.getOrPut(checkNotNull(section)) { mutableSetOf() }
                        .add(parser.getAttributeValue(null, "domain"))
                }
            }
        }
        return result
    }

    private companion object {
        const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
    }
}
