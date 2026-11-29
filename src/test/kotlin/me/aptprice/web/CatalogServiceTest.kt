package me.aptprice.web

import me.aptprice.model.Listing
import me.aptprice.model.MarketStatus
import me.aptprice.repository.SqliteDataRepository
import me.aptprice.service.BrowserArticleFetcher
import me.aptprice.service.NaverService
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.nio.file.Path

class CatalogServiceTest {

    @TempDir
    lateinit var tempDir: Path

    private val mapper = jacksonObjectMapper()
    private lateinit var db: SqliteDataRepository
    private lateinit var catalog: CatalogService

    private val fakeNaver = object : NaverService(mapper, BrowserArticleFetcher(mapper)) {
        override fun fetchRegionInfo(cortarNo: String) = when (cortarNo) {
            "4831011000" -> RegionInfo(cortarNo, "경상남도", "거제시", "상동동")
            "4831010900" -> RegionInfo(cortarNo, "경상남도", "거제시", "고현동")
            "1159010200" -> RegionInfo(cortarNo, "서울시", "동작구", "상도동")
            else -> error("unknown $cortarNo")
        }

        override fun listApartmentComplexes(cortarNo: String) = when (cortarNo) {
            "4831011000" -> listOf(ComplexInfo("141926", "더샵거제디클리브"), ComplexInfo("13810", "대동다숲"))
            "4831010900" -> listOf(ComplexInfo("5884", "고현주공"))
            else -> emptyList()
        }
    }

    @BeforeEach
    fun setUp() {
        db = SqliteDataRepository(mapper, fakeNaver, tempDir.resolve("t.db").toString(), false, false, 0)
        catalog = CatalogService(db)
        listOf("4831011000", "4831010900", "1159010200").forEach { db.registerRegion(it) }
        db.importComplexesFromNaver("4831011000")
        db.importComplexesFromNaver("4831010900")
        db.registerRegions(mapOf("경상남도거제시상동동" to "4831011000"))
    }

    @AfterEach
    fun tearDown() = db.close()

    private fun listing(
        no: String, price: Long, sqm: Double = 84.9, complex: String = "141926",
        status: MarketStatus = MarketStatus.ACTIVE, floor: String = "10/25",
    ) =
        Listing(
            entityId = no, articleNo = no, hscpNo = complex, title = "단지", regionName = "경상남도거제시상동동",
            price = price, floor = floor, areaSqm = sqm, areaSupplySqm = sqm * 1.3, areaExclusiveSqm = sqm,
            pyeong = (sqm * 1.3 / 3.3058).toInt(), url = "u", updatedAt = "2026-11-28T09:00:00", status = status,
        )

    @Test
    fun `regions show complex and live listing counts`() {
        db.saveAll(listOf(listing("a", 30000), listing("b", 31000, status = MarketStatus.OFF_MARKET)), exportJson = false)
        val sangdong = catalog.regions(null, null).single { it.dong == "상동동" }
        assertEquals("경상남도거제시상동동", sangdong.name)
        assertEquals(2, sangdong.complexCount)
        assertEquals(1, sangdong.listingCount)
        assertEquals(3, catalog.regions("경상남도", null).size + catalog.regions("서울시", null).size)
    }

    @Test
    fun `complex filters narrow by sido, sigungu, dong and name`() {
        assertEquals(3, catalog.complexes("경상남도", "거제시", null, null, null).size)
        assertEquals(listOf("5884"), catalog.complexes(null, null, "4831010900", null, null).map { it.complexNo })
        assertEquals(listOf("13810"), catalog.complexes(null, null, null, "다숲", null).map { it.complexNo })
        assertTrue(catalog.complexes("서울시", null, null, null, null).isEmpty())
    }

    @Test
    fun `median and bargain are computed per complex and size`() {
        db.saveAll(
            listOf(
                listing("a", 38000), listing("b", 38000), listing("c", 39000), listing("cheap", 30500),
                // 다른 평형은 중앙값에 섞이지 않는다
                listing("small", 25000, sqm = 74.9), listing("small2", 26000, sqm = 74.9),
            ),
            exportJson = false,
        )
        val all = catalog.listings(CatalogService.ListingQuery(cortarNo = "4831011000")).rows.associateBy { it.entityId }
        assertEquals(38000, all.getValue("cheap").medianPrice)
        assertEquals(-19.7, all.getValue("cheap").diffPct)
        assertNull(all.getValue("small").medianPrice) // 2건뿐이라 계산 안 함

        val bargains = catalog.listings(CatalogService.ListingQuery(cortarNo = "4831011000", bargainOnly = true)).rows
        assertEquals(listOf("cheap"), bargains.map { it.entityId })
    }

    @Test
    fun `first floor listings get a plus 10 point adjustment`() {
        db.saveAll(
            (1..5).map { listing("peer$it", 38000) } + listOf(
                listing("first", 30000, floor = "1/25"),   // 원래 −21.1% → 보정 −11.1% → 급매
                listing("first3", 33500, floor = "1/25"),  // 원래 −11.8% → 보정 −1.8% → 급매 아님
                listing("low", 33000, floor = "저/25"),     // 층 구간 표기는 보정 안 함 → −13.2% → 급매
            ),
            exportJson = false,
        )
        // 8건 정렬: 30000, 33000, 33500, 38000×5 → 중앙값 38000
        val rows = catalog.listings(CatalogService.ListingQuery(cortarNo = "4831011000")).rows.associateBy { it.entityId }
        assertEquals(38000, rows.getValue("first").medianPrice)

        assertEquals(-21.1, rows.getValue("first").rawDiffPct)
        assertEquals(10.0, rows.getValue("first").floorAdjustPct)
        assertEquals(-11.1, rows.getValue("first").diffPct)
        assertEquals(-11.8, rows.getValue("first3").rawDiffPct)
        assertEquals(-1.8, rows.getValue("first3").diffPct)
        assertEquals(0.0, rows.getValue("low").floorAdjustPct)
        assertEquals(-13.2, rows.getValue("low").diffPct)

        val bargains = catalog.listings(CatalogService.ListingQuery(cortarNo = "4831011000", bargainOnly = true)).rows
        assertEquals(setOf("first", "low"), bargains.map { it.entityId }.toSet())

        // 정렬도 보정값 기준: low(−13.2) → first(−11.1)
        val sorted = catalog.listings(CatalogService.ListingQuery(cortarNo = "4831011000", sort = "pct")).rows
        assertEquals(listOf("low", "first"), sorted.take(2).map { it.entityId })
    }

    @Test
    fun `listing filters and paging`() {
        db.saveAll((1..5).map { listing("l$it", 30000L + it * 1000) }, exportJson = false)
        val page = catalog.listings(CatalogService.ListingQuery(minPrice = 32000, sort = "price_desc", limit = 2))
        assertEquals(4, page.total)
        assertEquals(listOf("l5", "l4"), page.rows.map { it.entityId })
        assertEquals(0, catalog.listings(CatalogService.ListingQuery(sido = "서울시")).total)
    }

    @Test
    fun `fetch targets group selected complexes by dong`() {
        val targets = catalog.fetchTargets("경상남도", "거제시", null, emptySet())
        assertEquals(mapOf("경상남도거제시고현동" to setOf("5884"), "경상남도거제시상동동" to setOf("13810", "141926")),
            targets.associate { it.regionName to it.complexNos })
        val picked = catalog.fetchTargets(null, null, null, setOf("13810"))
        assertEquals(listOf("4831011000"), picked.map { it.cortarNo })
    }

    @Test
    fun `detail targets list complexes without households until they are filled`() {
        val before = catalog.detailTargets("경상남도", null, null, onlyMissing = true)
        assertEquals(setOf("141926", "13810", "5884"), before.flatMap { it.complexNos }.toSet())

        db.updateComplexDetail("141926", 1288, "2021")
        db.updateComplexDetail("13810", null, null) // 빈 값은 기존 값을 지우지 않는다

        val after = catalog.detailTargets("경상남도", null, null, onlyMissing = true).flatMap { it.complexNos }.toSet()
        assertEquals(setOf("13810", "5884"), after)
        val filled = catalog.complexes(null, null, "4831011000", "디클리브", null).single()
        assertEquals(1288, filled.households)
        assertEquals("2021", filled.approvedYear)
        assertEquals(3, catalog.detailTargets("경상남도", null, null, onlyMissing = false).sumOf { it.complexNos.size })
    }

    @Test
    fun `regions and complexes in use cannot be deleted`() {
        db.saveAll(listOf(listing("a", 30000)), exportJson = false)
        assertFalse(catalog.deleteRegion("4831011000"))        // 단지가 있음
        assertTrue(catalog.deleteRegion("1159010200"))         // 단지 없음
        assertFalse(catalog.deleteComplex("141926"))           // 매물이 있음
        assertTrue(catalog.deleteComplex("13810"))
    }
}
