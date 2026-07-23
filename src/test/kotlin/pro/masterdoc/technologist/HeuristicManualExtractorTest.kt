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

    @Test
    fun extractsInventoryNumber() {
        val text =
            """
            Паспорт насосного агрегата
            инв. № А-12
            Ежедневный осмотр и смазка подшипников.
            """.trimIndent()
        val pack = HeuristicManualExtractor.extract(text, "site-1", "doc-1")
        assertEquals("А-12", pack.inventoryNo)
    }

    @Test
    fun generalCategoryWhenNoCraneOrCompressorKeywords() {
        val text =
            """
            Руководство по эксплуатации насосного агрегата
            Техническое обслуживание по регламенту предприятия.
            """.trimIndent()
        val pack = HeuristicManualExtractor.extract(text, "site-1", "doc-1")
        assertEquals("general", pack.category)
    }

    @Test
    fun usesFirstLongLineAsAssetName() {
        val text =
            """
            Кратко
            Насосный агрегат центробежный типа НЦ-100
            Подробное описание режимов работы и обслуживания.
            """.trimIndent()
        val pack = HeuristicManualExtractor.extract(text, "site-1", "doc-1")
        assertEquals("general", pack.category)
        assertTrue(pack.assetName.contains("Насосный агрегат", ignoreCase = true))
    }
}
