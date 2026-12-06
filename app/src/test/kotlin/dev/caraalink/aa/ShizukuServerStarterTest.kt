package dev.caraalink.aa

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShizukuServerStarterTest {

    @Test
    fun parseBounds_computesCenter() {
        assertEquals(
            ShizukuServerStarter.TapPoint(1014, 150),
            ShizukuServerStarter.parseBounds("[948,84][1080,216]"),
        )
        assertNull(ShizukuServerStarter.parseBounds("invalid"))
    }

    @Test
    fun findOverflowButton_findsEnglishAndArabic() {
        val enXml = """
            <hierarchy rotation="0">
              <node index="0" class="android.widget.ImageView" content-desc="More options" bounds="[948,84][1080,216]" />
            </hierarchy>
        """.trimIndent()
        assertEquals(
            ShizukuServerStarter.TapPoint(1014, 150),
            ShizukuServerStarter.findOverflowButton(enXml),
        )

        val arXml = """
            <hierarchy rotation="0">
              <node index="0" class="android.widget.ImageView" content-desc="المزيد من الخيارات" bounds="[0,84][132,216]" />
            </hierarchy>
        """.trimIndent()
        assertEquals(
            ShizukuServerStarter.TapPoint(66, 150),
            ShizukuServerStarter.findOverflowButton(arXml),
        )
    }

    @Test
    fun findStartServerItem_findsStartAndDetectsStop() {
        val startXml = """
            <hierarchy rotation="0">
              <node text="Developer settings" bounds="[500,200][1000,300]" />
              <node text="Start head unit server" bounds="[500,320][1000,420]" />
            </hierarchy>
        """.trimIndent()
        assertEquals(
            ShizukuServerStarter.TapPoint(750, 370),
            ShizukuServerStarter.findStartServerItem(startXml),
        )
        assertFalse(ShizukuServerStarter.isServerAlreadyRunningInMenu(startXml))

        val stopXml = """
            <hierarchy rotation="0">
              <node text="Stop head unit server" bounds="[500,320][1000,420]" />
            </hierarchy>
        """.trimIndent()
        assertNull(ShizukuServerStarter.findStartServerItem(stopXml))
        assertTrue(ShizukuServerStarter.isServerAlreadyRunningInMenu(stopXml))
    }
}
