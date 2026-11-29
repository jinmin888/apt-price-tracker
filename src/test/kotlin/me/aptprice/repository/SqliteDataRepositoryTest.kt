package me.aptprice.repository

import me.aptprice.model.Listing
import me.aptprice.model.MarketStatus
import me.aptprice.model.TargetComplex
import me.aptprice.model.TargetRegion
import me.aptprice.model.TargetSpec
import me.aptprice.service.BrowserArticleFetcher
import me.aptprice.service.NaverService
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.nio.file.Path
import java.sql.DriverManager

class SqliteDataRepositoryTest {

    @TempDir
    lateinit var tempDir: Path

    private val mapper = jacksonObjectMapper()
    private val opened = mutableListOf<SqliteDataRepository>()

    /** 네이버를 호출하지 않는 가짜. 지역 이름과 동 단지 목록을 고정값으로 돌려준다. */
    private val fakeNaver = object : NaverService(mapper, BrowserArticleFetcher(mapper)) {
        val regionLookups = mutableListOf<String>()

        override fun fetchRegionInfo(cortarNo: String): RegionInfo {
            regionLookups += cortarNo
            return when (cortarNo) {
                "1159010200" -> RegionInfo(cortarNo, "서울시", "동작구", "상도동")
                "4831010900" -> RegionInfo(cortarNo, "경상남도", "거제시", "고현동")
                else -> error("unknown $cortarNo")
            }
        }

        override fun listApartmentComplexes(cortarNo: String): List<ComplexInfo> =
            if (cortarNo == "4831010900") listOf(
                ComplexInfo("5884", "고현주공"), ComplexInfo("9001", "작은단지"), ComplexInfo("7777", "가온팰리스(도시형)"),
            )
            else emptyList()
    }

    private fun repo(minHouseholds: Int = 0): SqliteDataRepository = SqliteDataRepository(
        objectMapper = mapper,
        naverService = fakeNaver,
        dbPath = tempDir.resolve("test.db").toString(),
        exportJson = false,
        importJsonIfEmpty = false,
        regionShard = 0,
        minHouseholds = minHouseholds,
    ).also { opened += it }

    @AfterEach
    fun closeAll() = opened.forEach { it.close() }

    private fun query(sql: String): List<List<Any?>> =
        DriverManager.getConnection("jdbc:sqlite:${tempDir.resolve("test.db")}").use { c ->
            c.createStatement().use { st ->
                st.executeQuery(sql).use { rs ->
                    val n = rs.metaData.columnCount
                    buildList { while (rs.next()) add((1..n).map { rs.getObject(it) }) }
                }
            }
        }

    private fun listing(
        articleNo: String,
        price: Long,
        status: MarketStatus = MarketStatus.ACTIVE,
        regionName: String = "서울동작_상도동",
        hscpNo: String = "9194",
        updatedAt: String = "2026-11-28T09:00:00",
    ) = Listing(
        entityId = articleNo,
        articleNo = articleNo,
        hscpNo = hscpNo,
        title = "래미안상도3차",
        tagList = listOf("역세권"),
        regionName = regionName,
        price = price,
        floor = "중/23",
        areaSqm = 84.9,
        areaSupplySqm = 112.4,
        areaExclusiveSqm = 84.9,
        pyeong = 34,
        url = "https://fin.land.naver.com/articles/$articleNo",
        updatedAt = updatedAt,
        status = status,
    )

    @Test
    fun `saved listings load back with the region name the runner registered`() {
        val repo = repo()
        val failed = repo.registerRegions(mapOf("서울동작_상도동" to "1159010200"))
        assertTrue(failed.isEmpty())

        repo.saveAll(listOf(listing("a1", 150000)))
        val loaded = repo.loadAll().getValue("a1")

        assertEquals("서울동작_상도동", loaded.regionName)
        assertEquals(150000, loaded.price)
        assertEquals(listOf("역세권"), loaded.tagList)
        assertEquals(34, loaded.pyeong)
        assertEquals(listOf(listOf<Any?>("서울시동작구상도동")), query("SELECT name FROM regions"))
    }

    @Test
    fun `price history is added only when the price changes and status changes are recorded`() {
        val repo = repo()
        repo.registerRegions(mapOf("서울동작_상도동" to "1159010200"))
        repo.startRun("TEST")

        repo.saveAll(listOf(listing("a1", 150000, updatedAt = "2026-11-28T09:00:00")))
        repo.saveAll(listOf(listing("a1", 150000, updatedAt = "2026-11-28T13:00:00")))
        repo.saveAll(listOf(listing("a1", 148000, updatedAt = "2026-11-29T09:00:00")))
        repo.saveAll(listOf(listing("a1", 148000, MarketStatus.OFF_MARKET_CANDIDATE, updatedAt = "2026-11-29T13:00:00")))
        repo.finishRun(RunResult.OK, RunStats(1, 1, 0, 0))

        assertEquals(
            listOf(listOf<Any?>(150000, "2026-11-28T09:00:00"), listOf<Any?>(148000, "2026-11-29T09:00:00")),
            query("SELECT price, observed_at FROM listing_price_history ORDER BY id"),
        )
        assertEquals(
            listOf(listOf<Any?>(null, "ACTIVE"), listOf<Any?>("ACTIVE", "OFF_MARKET_CANDIDATE")),
            query("SELECT from_status, to_status FROM listing_status_history ORDER BY id"),
        )
        assertEquals(listOf(listOf<Any?>("TEST", "OK", 1)), query("SELECT runner, result, new_visible FROM collection_runs"))
        // 두 가격 기록 모두 같은 실행(run) 안에서 저장됐다.
        assertEquals(2, query("SELECT COUNT(*) FROM listing_price_history WHERE run_id IS NOT NULL").single().single())
    }

    @Test
    fun `saving one filter does not delete listings of another region`() {
        val repo = repo()
        repo.registerRegions(mapOf("서울동작_상도동" to "1159010200", "경남거제_고현동" to "4831010900"))
        repo.saveAll(listOf(listing("seoul-1", 150000)))
        repo.saveAll(listOf(listing("geoje-1", 40000, regionName = "경남거제_고현동", hscpNo = "5884")))

        assertEquals(setOf("seoul-1", "geoje-1"), repo.loadAll().keys)
    }

    @Test
    fun `saved data is in the main db file, not only in the WAL file`() {
        val repo = repo()
        repo.registerRegions(mapOf("서울동작_상도동" to "1159010200"))
        repo.saveAll(listOf(listing("a1", 150000), listing("a2", 160000)))

        // .db 파일만 복사하면(-wal 없이) .db만 읽는 뷰어와 같은 상황이 된다.
        val copy = tempDir.resolve("copy.db")
        java.nio.file.Files.copy(tempDir.resolve("test.db"), copy)
        val count = DriverManager.getConnection("jdbc:sqlite:$copy").use { c ->
            c.createStatement().use { st -> st.executeQuery("SELECT COUNT(*) FROM listings").use { it.next(); it.getInt(1) } }
        }
        assertEquals(2, count)
    }

    @Test
    fun `complexes with an excluded keyword are skipped on import and purged on open`() {
        val repo = repo()
        repo.registerRegion("4831010900")
        assertEquals(2, repo.importComplexesFromNaver("4831010900")) // 도시형 1개 제외
        assertEquals(setOf("5884", "9001"), query("SELECT complex_no FROM complexes").map { it.single() }.toSet())

        // 예전에 들어간 도시형 단지: 매물이 없는 것은 지우고, 매물이 있는 것은 남긴다.
        repo.withConnection { c ->
            c.createStatement().use {
                it.execute("INSERT INTO complexes (complex_no, cortar_no, name, updated_at) VALUES ('8001', '4831010900', '더뷰(도시형)', 'x')")
                it.execute("INSERT INTO complexes (complex_no, cortar_no, name, updated_at) VALUES ('8002', '4831010900', '노블리안(도시형)', 'x')")
            }
        }
        repo.registerRegions(mapOf("경남거제_고현동" to "4831010900"))
        repo.saveAll(listOf(listing("kept", 30000, regionName = "경남거제_고현동", hscpNo = "8002")))
        repo.close()

        repo().loadAll() // 새로 열 때 정리된다
        assertEquals(setOf("5884", "9001", "8002"), query("SELECT complex_no FROM complexes").map { it.single() }.toSet())
    }

    @Test
    fun `complexes under the minimum household count are removed, unknown ones are kept`() {
        val repo = repo(minHouseholds = 200)
        repo.registerRegion("4831010900")
        repo.importComplexesFromNaver("4831010900") // 5884, 9001 — 세대수 모름 → 남음
        assertEquals(setOf("5884", "9001"), query("SELECT complex_no FROM complexes").map { it.single() }.toSet())

        assertEquals(false, repo.updateComplexDetail("5884", 740, "1995"))   // 기준 이상 → 남음
        assertEquals(true, repo.updateComplexDetail("9001", 18, "2002"))     // 기준 미달 → 바로 삭제
        assertEquals(listOf("5884"), query("SELECT complex_no FROM complexes").map { it.single() })

        // 매물이 있는 기준 미달 단지는 남긴다
        repo.withConnection { c ->
            c.createStatement().use {
                it.execute("INSERT INTO complexes (complex_no, cortar_no, name, households, updated_at) VALUES ('8100', '4831010900', '작은데매물있음', 50, 'x')")
                it.execute("INSERT INTO complexes (complex_no, cortar_no, name, households, updated_at) VALUES ('8101', '4831010900', '작은단지2', 120, 'x')")
            }
        }
        repo.registerRegions(mapOf("경남거제_고현동" to "4831010900"))
        repo.saveAll(listOf(listing("k", 20000, regionName = "경남거제_고현동", hscpNo = "8100")))
        repo.close()

        repo(minHouseholds = 200).loadAll() // 새로 열 때 정리
        assertEquals(setOf("5884", "8100"), query("SELECT complex_no FROM complexes").map { it.single() }.toSet())
    }

    @Test
    fun `listings of an unknown region are skipped instead of failing`() {
        val repo = repo()
        repo.saveAll(listOf(listing("x1", 1000, regionName = "어딘가_모르는동", hscpNo = "777")))
        assertTrue(repo.loadAll().isEmpty())
    }

    @Test
    fun `regions are looked up once and reused on later runs`() {
        repo().registerRegions(mapOf("서울동작_상도동" to "1159010200"))
        repo().registerRegions(mapOf("서울동작_상도동" to "1159010200"))
        assertEquals(listOf("1159010200"), fakeNaver.regionLookups)
    }

    @Test
    fun `filter targets combine picked complexes and whole-dong selections`() {
        val repo = repo()
        val spec = TargetSpec(
            description = "테스트",
            minHouseholds = 500,
            regions = listOf(
                TargetRegion(
                    name = "서울동작_상도동",
                    cortarNo = "1159010200",
                    complexes = listOf(TargetComplex("9194", "래미안상도3차", 1656, "2004")),
                ),
            ),
        )
        repo.syncFilterSetting("pick", spec, 20, 39)
        // 동 전체 선택은 DB에서만 지정한다. 고현동 단지는 아직 하나도 등록돼 있지 않다.
        repo.registerRegions(mapOf("경남거제_고현동" to "4831010900"))
        DriverManager.getConnection("jdbc:sqlite:${tempDir.resolve("test.db")}").use { c ->
            c.createStatement().use { it.execute("INSERT INTO filter_setting_regions VALUES ('pick', '4831010900', 1)") }
        }

        val targets = repo.loadFilterTargets("pick")!!

        val byRegion = targets.regions.associate { it.name to it.complexes.map { c -> c.no }.toSet() }
        assertEquals(
            mapOf("경상남도거제시고현동" to setOf("5884", "9001"), "서울시동작구상도동" to setOf("9194")),
            byRegion,
        )
        assertEquals(1656, targets.regions.first { it.cortarNo == "1159010200" }.complexes.single().households)
    }

    @Test
    fun `re-syncing a target file drops complexes removed from it but keeps their listings`() {
        val repo = repo()
        fun spec(vararg nos: String) = TargetSpec(
            regions = listOf(TargetRegion("서울동작_상도동", "1159010200", nos.map { TargetComplex(it, "단지$it") })),
        )
        repo.syncFilterSetting("f", spec("9194", "22491"), 20, 39)
        repo.registerRegions(mapOf("서울동작_상도동" to "1159010200"))
        repo.saveAll(listOf(listing("a1", 150000, hscpNo = "22491")))

        repo.syncFilterSetting("f", spec("9194"), 20, 39)

        assertEquals(listOf("9194"), repo.loadFilterTargets("f")!!.regions.single().complexes.map { it.no })
        assertEquals(setOf("a1"), repo.loadAll().keys)
    }
}
