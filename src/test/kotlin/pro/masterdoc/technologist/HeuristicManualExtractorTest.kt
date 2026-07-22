package pro.masterdoc.technologist

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HeuristicManualExtractorTest {
    @Test
    fun extractsCraneBeamPackage() {
        val text =
            """
            Паспорт и руководство по эксплуатации балки концевые опорные
            1. Ежедневно: осмотр концевых балок.
            2. Раз в месяц смазывать редуктор.
            """.trimIndent()
        val pack = HeuristicManualExtractor.extract(text, "site-1", "doc-1")
        assertEquals("lifting", pack.category)
        assertTrue(pack.assetName.contains("балк", ignoreCase = true) || pack.assetName.contains("Кран", ignoreCase = true))
        assertTrue(pack.description!!.contains("Грузоподъём") || pack.description!!.contains("кран-балка"))
        assertTrue(pack.itemsJson.contains("inspection"))
        assertTrue(pack.mapTitle.startsWith("ППР:"))
    }

    @Test
    fun extractsCompressorPackage() {
        val pack =
            HeuristicManualExtractor.extract(
                "Руководство по эксплуатации компрессорной установки КХ-100",
                "site-1",
                "doc-1",
            )
        assertEquals("refrigeration", pack.category)
        assertTrue(pack.assetName.contains("компрессор", ignoreCase = true))
    }
}
