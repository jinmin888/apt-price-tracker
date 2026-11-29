package me.aptprice.repository

import jakarta.annotation.PreDestroy
import me.aptprice.model.Listing
import me.aptprice.model.MarketStatus
import me.aptprice.model.TargetComplex
import me.aptprice.model.TargetRegion
import me.aptprice.model.TargetSpec
import me.aptprice.service.NaverService
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.core.io.ClassPathResource
import org.springframework.stereotype.Repository
import tools.jackson.databind.ObjectMapper
import tools.jackson.module.kotlin.readValue
import java.nio.file.Files
import java.nio.file.Paths
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Types
import java.time.LocalDateTime

/**
 * storage.type=sqlite. 매물을 data/aptprice.db(SQLite)에 저장한다. 스키마: resources/db/schema.sql
 *
 * - 매물은 바뀐 행만 upsert하고 지우지 않는다. 그래서 대상 파일을 바꿔 실행해도 다른 지역 이력이 남는다.
 * - 호가가 바뀔 때마다 listing_price_history, 상태가 바뀔 때마다 listing_status_history 에 1행을 남긴다.
 * - run-progress 는 지금처럼 JSON 파일을 쓴다.
 * - export-json=true 이면 저장 후 기존 JSON 파일도 같이 써서, 대시보드·워크플로우를 그대로 쓸 수 있다.
 * - DB가 비어 있고 import-json-if-empty=true 이면, 첫 loadAll() 때 기존 JSON 매물을 한 번 가져온다.
 */
@Repository
@ConditionalOnProperty(name = ["storage.type"], havingValue = "sqlite")
class SqliteDataRepository(
    private val objectMapper: ObjectMapper,
    private val naverService: NaverService,
    @Value("\${storage.sqlite.path:data/aptprice.db}") private val dbPath: String,
    @Value("\${storage.sqlite.export-json:true}") private val exportJson: Boolean,
    @Value("\${storage.sqlite.import-json-if-empty:true}") private val importJsonIfEmpty: Boolean,
    @Value("\${bot.safe.region-shard:0}") regionShard: Int,
    /** 이름에 이 단어가 들어간 단지는 등록하지 않고, 있으면 지운다(쉼표로 여러 개). 예: 도시형생활주택 */
    @Value("\${storage.sqlite.exclude-complex-keywords:도시형}") excludeComplexKeywords: String = "도시형",
    /** 세대수가 이보다 적은 단지는 지운다(세대수를 모르는 단지는 남김). 0이면 끔. */
    @Value("\${storage.sqlite.min-households:200}") private val minHouseholds: Int = 0,
) : ListingRepository {
    private val log = LoggerFactory.getLogger(javaClass)

    /** run-progress 파일과 대시보드용 JSON 내보내기는 기존 파일 저장소에 맡긴다. */
    private val jsonFiles = FileDataRepository(objectMapper, regionShard)

    private val connection: Connection by lazy { openConnection() }

    private val excludeKeywords: List<String> =
        excludeComplexKeywords.split(",").map { it.trim() }.filter { it.isNotEmpty() }

    /** 제외 대상 단지 이름인지 (예: "가온팰리스(도시형)") */
    fun isExcludedComplex(name: String): Boolean = excludeKeywords.any { name.contains(it) }

    // 이번 실행에서 runner가 쓰는 지역 이름 ↔ 법정동 코드
    private val cortarByRegionName = mutableMapOf<String, String>()
    private val regionNameByCortar = mutableMapOf<String, String>()
    private var currentRunId: Long? = null

    override val supportsFilterSettings: Boolean get() = true

    // ---------------------------------------------------------------- 연결·스키마

    private fun openConnection(): Connection {
        val path = Paths.get(dbPath)
        path.toAbsolutePath().parent?.let { if (!Files.exists(it)) Files.createDirectories(it) }
        val conn = DriverManager.getConnection("jdbc:sqlite:$path")
        conn.createStatement().use { st ->
            st.execute("PRAGMA foreign_keys = ON")
            st.execute("PRAGMA journal_mode = WAL")
        }
        applySchema(conn)
        purgeExcludedComplexes(conn)
        log.info("SQLite 연결 완료 (path={})", path.toAbsolutePath())
        return conn
    }

    /**
     * 제외 대상 단지를 지운다: 이름에 제외 단어가 있거나, 세대수가 min-households 미만인 단지.
     * 세대수를 아직 모르는 단지(NULL)는 남긴다. 세대수를 불러오면 그때 다시 판단한다.
     * 매물·수집 필터·실거래가 연결된 단지는 기록을 잃지 않도록 남기고 경고만 한다.
     * @return 지운 단지 수
     */
    private fun purgeExcludedComplexes(conn: Connection, complexNo: String? = null): Int {
        val rules = buildList {
            excludeKeywords.forEach { _ -> add("c.name LIKE ?") }
            if (minHouseholds > 0) add("(c.households IS NOT NULL AND c.households < $minHouseholds)")
        }
        if (rules.isEmpty()) return 0
        val match = "(" + rules.joinToString(" OR ") + ")" + if (complexNo != null) " AND c.complex_no = ?" else ""
        val inUse = """
            EXISTS (SELECT 1 FROM listings l WHERE l.complex_no = c.complex_no)
            OR EXISTS (SELECT 1 FROM filter_setting_complexes f WHERE f.complex_no = c.complex_no)
            OR EXISTS (SELECT 1 FROM trades t WHERE t.complex_no = c.complex_no)
        """.trimIndent()
        fun PreparedStatement.bindArgs() {
            excludeKeywords.forEachIndexed { i, k -> setString(i + 1, "%$k%") }
            if (complexNo != null) setString(excludeKeywords.size + 1, complexNo)
        }

        val deleted = conn.prepareStatement(
            "DELETE FROM complexes WHERE complex_no IN (SELECT c.complex_no FROM complexes c WHERE $match AND NOT ($inUse))"
        ).use { ps -> ps.bindArgs(); ps.executeUpdate() }
        val kept = conn.prepareStatement("SELECT COUNT(*) FROM complexes c WHERE $match AND ($inUse)").use { ps ->
            ps.bindArgs(); ps.executeQuery().use { it.next(); it.getInt(1) }
        }
        val rule = "제외 단어 $excludeKeywords" + if (minHouseholds > 0) ", ${minHouseholds}세대 미만" else ""
        if (deleted > 0 && complexNo == null) log.info("{} 단지 {}개를 지웠습니다", rule, deleted)
        if (kept > 0 && complexNo == null) log.warn("{} 단지 {}개는 매물·필터·실거래가 있어 남겨 두었습니다", rule, kept)
        return deleted
    }

    private fun applySchema(conn: Connection) {
        val sql = ClassPathResource("db/schema.sql").inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        val statements = sql.lines()
            .map { line -> line.substringBefore("--") }
            .joinToString("\n")
            .split(";")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        conn.createStatement().use { st -> statements.forEach(st::execute) }
    }

    /** 웹 화면 조회·관리용. 같은 연결을 쓰므로 다른 저장 작업과 겹치지 않게 잠근다. */
    @Synchronized
    fun <T> withConnection(block: (Connection) -> T): T = block(connection)

    /** 동 하나를 등록한다(이미 있으면 그대로). 네이버 지역 API를 쓴다. */
    @Synchronized
    fun registerRegion(cortarNo: String): Boolean = ensureRegion(cortarNo)

    /** 동의 아파트 단지를 네이버 단지 목록으로 채운다. @return 새로 등록한 단지 수 */
    @Synchronized
    fun importComplexesFromNaver(cortarNo: String): Int {
        val all = naverService.listApartmentComplexes(cortarNo)
        val complexes = all.filterNot { isExcludedComplex(it.hscpNm) }
        var added = 0
        transaction {
            connection.prepareStatement(
                "INSERT OR IGNORE INTO complexes (complex_no, cortar_no, name, updated_at) VALUES (?, ?, ?, ?)"
            ).use { ps ->
                for (c in complexes) {
                    ps.setString(1, c.hscpNo)
                    ps.setString(2, cortarNo)
                    ps.setString(3, c.hscpNm)
                    ps.setString(4, now())
                    added += ps.executeUpdate()
                }
            }
        }
        purgeExcludedComplexes(connection)
        log.info("단지 불러오기: {} → 전체 {}개, 제외 {}개, 신규 {}개", cortarNo, all.size, all.size - complexes.size, added)
        return added
    }

    /**
     * 단지 세대수·사용승인 연도를 채운다. 빈 값은 기존 값을 지우지 않는다.
     * 채운 세대수가 min-households 미만이면(매물·필터가 없을 때) 단지를 바로 지운다.
     * @return 기준 미달로 지웠으면 true
     */
    @Synchronized
    fun updateComplexDetail(complexNo: String, households: Int?, approvedYear: String?): Boolean {
        connection.prepareStatement(
            """UPDATE complexes SET households = COALESCE(?, households),
                 approved_year = COALESCE(?, approved_year), updated_at = ?
               WHERE complex_no = ?""".trimIndent()
        ).use { ps ->
            if (households == null) ps.setNull(1, Types.INTEGER) else ps.setInt(1, households)
            ps.setString(2, approvedYear)
            ps.setString(3, now())
            ps.setString(4, complexNo)
            ps.executeUpdate()
        }
        return purgeExcludedComplexes(connection, complexNo) > 0
    }

    @PreDestroy
    @Synchronized
    fun close() {
        runCatching {
            if (!connection.isClosed) {
                checkpoint()
                connection.close()
            }
        }
    }

    /**
     * WAL에 쌓인 변경을 본 파일(aptprice.db)로 옮긴다. 안 하면 데이터가 -wal 파일에만 남아,
     * .db 파일만 읽는 뷰어(VS Code 확장 등)나 파일 복사본에서는 비어 보인다.
     * 다른 프로그램이 DB를 열고 있으면 일부만 옮겨질 수 있다(busy). 그때는 경고만 남긴다.
     */
    private fun checkpoint() {
        connection.createStatement().use { st ->
            st.executeQuery("PRAGMA wal_checkpoint(TRUNCATE)").use { rs ->
                if (rs.next() && rs.getInt(1) != 0) {
                    log.warn(
                        "WAL 체크포인트가 다른 연결 때문에 끝나지 않았습니다 (log={}, checkpointed={}). DB를 연 프로그램을 닫아 주세요.",
                        rs.getInt(2), rs.getInt(3)
                    )
                }
            }
        }
    }

    private inline fun <T> transaction(block: () -> T): T {
        val conn = connection
        conn.autoCommit = false
        try {
            val result = block()
            conn.commit()
            return result
        } catch (e: Exception) {
            conn.rollback()
            throw e
        } finally {
            conn.autoCommit = true
        }
    }

    private fun now(): String = LocalDateTime.now().toString()

    // ---------------------------------------------------------------- 지역·단지

    @Synchronized
    override fun registerRegions(regions: Map<String, String>): Set<String> {
        val failed = mutableSetOf<String>()
        regions.forEach { (name, cortarNo) ->
            if (ensureRegion(cortarNo)) {
                cortarByRegionName[name] = cortarNo
                regionNameByCortar[cortarNo] = name
            } else {
                failed += name
            }
        }
        if (failed.isNotEmpty()) log.warn("지역 자동 등록 실패 {}개: {}", failed.size, failed)
        return failed
    }

    /** regions 에 없으면 네이버 지역 API로 시도/시군구/동 이름을 받아 등록한다. */
    private fun ensureRegion(cortarNo: String): Boolean {
        if (regionExists(cortarNo)) return true
        val info = runCatching { naverService.fetchRegionInfo(cortarNo) }
            .onFailure { log.warn("지역 정보 조회 실패 (cortarNo={}): {}", cortarNo, it.message) }
            .getOrNull() ?: return false
        connection.prepareStatement(
            "INSERT OR IGNORE INTO regions (cortar_no, sido, sigungu, dong) VALUES (?, ?, ?, ?)"
        ).use { ps ->
            ps.setString(1, info.cortarNo)
            ps.setString(2, info.sido)
            ps.setString(3, info.sigungu)
            ps.setString(4, info.dong)
            ps.executeUpdate()
        }
        log.info("지역 자동 등록: {}{}{} ({})", info.sido, info.sigungu, info.dong, cortarNo)
        return true
    }

    private fun regionExists(cortarNo: String): Boolean =
        connection.prepareStatement("SELECT 1 FROM regions WHERE cortar_no = ?").use { ps ->
            ps.setString(1, cortarNo)
            ps.executeQuery().use { it.next() }
        }

    private fun complexCortar(complexNo: String): String? =
        connection.prepareStatement("SELECT cortar_no FROM complexes WHERE complex_no = ?").use { ps ->
            ps.setString(1, complexNo)
            ps.executeQuery().use { if (it.next()) it.getString(1) else null }
        }

    /** 단지가 없으면 최소 정보(번호·동·이름)로 등록한다. 세대수 등은 대상 파일 동기화 때 채운다. */
    private fun ensureComplex(complexNo: String, cortarNo: String, name: String) {
        connection.prepareStatement(
            "INSERT OR IGNORE INTO complexes (complex_no, cortar_no, name, updated_at) VALUES (?, ?, ?, ?)"
        ).use { ps ->
            ps.setString(1, complexNo)
            ps.setString(2, cortarNo)
            ps.setString(3, name)
            ps.setString(4, now())
            ps.executeUpdate()
        }
    }

    // ---------------------------------------------------------------- 매물

    @Synchronized
    override fun loadAll(): Map<String, Listing> {
        if (importJsonIfEmpty && countListings() == 0) importFromJson()
        val sql = """
            SELECT l.*, c.cortar_no, r.name AS region_name
            FROM listings l
            JOIN complexes c ON c.complex_no = l.complex_no
            JOIN regions r ON r.cortar_no = c.cortar_no
        """.trimIndent()
        val result = linkedMapOf<String, Listing>()
        connection.createStatement().use { st ->
            st.executeQuery(sql).use { rs ->
                while (rs.next()) {
                    val listing = rs.toListing()
                    result[listing.normalizedEntityId()] = listing
                }
            }
        }
        return result
    }

    private fun countListings(): Int =
        connection.createStatement().use { st -> st.executeQuery("SELECT COUNT(*) FROM listings").use { it.next(); it.getInt(1) } }

    private fun importFromJson() {
        val old = jsonFiles.loadAll().values
        if (old.isEmpty()) return
        val skipped = saveListings(old.toList())
        log.info("기존 JSON 매물 가져오기 완료: {}건 (지역 미등록으로 건너뜀 {}건)", old.size - skipped, skipped)
    }

    override fun saveAll(listings: List<Listing>) = saveAll(listings, exportJson)

    /** 웹 수집처럼 일부 단지만 저장할 때는 exportJson=false 로 JSON 파일을 덮어쓰지 않는다. */
    @Synchronized
    fun saveAll(listings: List<Listing>, exportJson: Boolean) {
        val skipped = saveListings(listings)
        log.info("SQLite 저장 완료 ({}건, 건너뜀 {}건, path={})", listings.size - skipped, skipped, dbPath)
        checkpoint()
        if (exportJson) jsonFiles.saveAll(listings)
    }

    /** @return 지역을 몰라 저장하지 못한 매물 수 */
    private fun saveListings(listings: List<Listing>): Int = transaction {
        val previous = loadPriceAndStatus()
        var skipped = 0
        connection.prepareStatement(UPSERT_LISTING).use { upsert ->
            connection.prepareStatement(INSERT_PRICE_HISTORY).use { priceHist ->
                connection.prepareStatement(INSERT_STATUS_HISTORY).use { statusHist ->
                    for (listing in listings) {
                        val cortarNo = cortarByRegionName[listing.regionName]
                            ?: complexCortar(listing.hscpNo)
                        if (cortarNo == null || listing.hscpNo.isBlank()) {
                            skipped += 1
                            continue
                        }
                        ensureComplex(listing.hscpNo, cortarNo, listing.title)

                        val entityId = listing.normalizedEntityId()
                        upsert.bindListing(entityId, listing)
                        upsert.executeUpdate()

                        val before = previous[entityId]
                        if (before == null || before.first != listing.price) {
                            priceHist.setString(1, entityId)
                            priceHist.setLong(2, listing.price)
                            priceHist.setString(3, listing.updatedAt)
                            priceHist.setNullableLong(4, currentRunId)
                            priceHist.executeUpdate()
                        }
                        if (before == null || before.second != listing.status.name) {
                            statusHist.setString(1, entityId)
                            statusHist.setString(2, before?.second)
                            statusHist.setString(3, listing.status.name)
                            statusHist.setString(4, listing.statusChangedAt)
                            statusHist.setNullableLong(5, currentRunId)
                            statusHist.executeUpdate()
                        }
                    }
                }
            }
        }
        if (skipped > 0) log.warn("지역을 몰라 저장하지 못한 매물 {}건 (registerRegions 누락?)", skipped)
        skipped
    }

    private fun loadPriceAndStatus(): Map<String, Pair<Long, String>> {
        val out = HashMap<String, Pair<Long, String>>()
        connection.createStatement().use { st ->
            st.executeQuery("SELECT entity_id, price, status FROM listings").use { rs ->
                while (rs.next()) out[rs.getString(1)] = rs.getLong(2) to rs.getString(3)
            }
        }
        return out
    }

    private fun PreparedStatement.bindListing(entityId: String, l: Listing) {
        setString(1, entityId)
        setString(2, l.articleNo)
        setString(3, l.hscpNo)
        setString(4, l.sameAddrHash)
        setString(5, l.buildingName)
        setString(6, l.title)
        setString(7, l.featureDesc)
        setString(8, objectMapper.writeValueAsString(l.tagList))
        setLong(9, l.price)
        setString(10, l.floor)
        setDouble(11, l.areaSupplySqm)
        setDouble(12, l.areaExclusiveSqm)
        setInt(13, l.pyeong)
        setString(14, l.url)
        setString(15, l.status.name)
        setInt(16, l.missCount)
        setString(17, l.firstSeenAt.ifBlank { l.updatedAt })
        setString(18, l.lastSeenAt.ifBlank { l.updatedAt })
        setString(19, l.statusChangedAt.ifBlank { l.updatedAt })
        setString(20, l.offMarketAt)
        setString(21, l.updatedAt)
    }

    private fun ResultSet.toListing(): Listing {
        val supply = getDouble("area_supply_sqm")
        val exclusive = getDouble("area_exclusive_sqm")
        val cortarNo = getString("cortar_no")
        return Listing(
            entityId = getString("entity_id"),
            articleNo = getString("article_no"),
            hscpNo = getString("complex_no"),
            sameAddrHash = getString("same_addr_hash").orEmpty(),
            buildingName = getString("building_name").orEmpty(),
            title = getString("title"),
            featureDesc = getString("feature_desc").orEmpty(),
            tagList = getString("tags")?.let { runCatching { objectMapper.readValue<List<String>>(it) }.getOrNull() }.orEmpty(),
            // runner가 등록한 이름을 우선한다. 그래야 merger의 successfulRegions 비교가 맞는다.
            regionName = regionNameByCortar[cortarNo] ?: getString("region_name"),
            price = getLong("price"),
            floor = getString("floor").orEmpty(),
            areaSqm = if (exclusive > 0.0) exclusive else supply,
            areaSupplySqm = supply,
            areaExclusiveSqm = exclusive,
            pyeong = getInt("pyeong"),
            url = getString("url").orEmpty(),
            updatedAt = getString("updated_at"),
            firstSeenAt = getString("first_seen_at"),
            lastSeenAt = getString("last_seen_at"),
            status = MarketStatus.valueOf(getString("status")),
            statusChangedAt = getString("status_changed_at"),
            offMarketAt = getString("off_market_at"),
            missCount = getInt("miss_count"),
        )
    }

    // ---------------------------------------------------------------- 실행 기록

    @Synchronized
    override fun loadRunProgress(): RunProgress? = jsonFiles.loadRunProgress()

    @Synchronized
    override fun saveRunProgress(progress: RunProgress) = jsonFiles.saveRunProgress(progress)

    @Synchronized
    override fun startRun(runner: String, filterSettingId: String?) {
        connection.prepareStatement(
            "INSERT INTO collection_runs (runner, filter_setting_id, started_at, result) VALUES (?, ?, ?, 'RUNNING')"
        ).use { ps ->
            ps.setString(1, runner)
            ps.setString(2, filterSettingId)
            ps.setString(3, now())
            ps.executeUpdate()
        }
        currentRunId = connection.createStatement().use { st ->
            st.executeQuery("SELECT last_insert_rowid()").use { it.next(); it.getLong(1) }
        }
    }

    @Synchronized
    override fun recordRegionResult(regionName: String, result: RegionResult, listingCount: Int?, message: String?) {
        val runId = currentRunId ?: return
        val cortarNo = cortarByRegionName[regionName] ?: return
        connection.prepareStatement(
            "INSERT OR REPLACE INTO run_regions (run_id, cortar_no, result, listing_count, message) VALUES (?, ?, ?, ?, ?)"
        ).use { ps ->
            ps.setLong(1, runId)
            ps.setString(2, cortarNo)
            ps.setString(3, result.name)
            if (listingCount == null) ps.setNull(4, Types.INTEGER) else ps.setInt(4, listingCount)
            ps.setString(5, message?.take(500))
            ps.executeUpdate()
        }
    }

    @Synchronized
    override fun finishRun(result: RunResult, stats: RunStats?) {
        val runId = currentRunId ?: return
        connection.prepareStatement(
            """UPDATE collection_runs SET finished_at = ?, result = ?,
               new_visible = ?, candidate_changed = ?, off_market_changed = ?, relisted_changed = ?
               WHERE id = ?""".trimIndent()
        ).use { ps ->
            ps.setString(1, now())
            ps.setString(2, result.name)
            ps.setNullableInt(3, stats?.newVisible)
            ps.setNullableInt(4, stats?.candidateChanged)
            ps.setNullableInt(5, stats?.offMarketChanged)
            ps.setNullableInt(6, stats?.relistedChanged)
            ps.setLong(7, runId)
            ps.executeUpdate()
        }
        currentRunId = null
    }

    // ---------------------------------------------------------------- 필터 설정

    @Synchronized
    override fun syncFilterSetting(id: String, spec: TargetSpec, minPyeong: Int, maxPyeong: Int) {
        // 지역 등록은 네트워크를 쓰므로 트랜잭션 밖에서 먼저 한다.
        val missing = spec.regions.filterNot { ensureRegion(it.cortarNo) }.map { it.name }
        if (missing.isNotEmpty()) log.warn("필터 {} 동기화: 지역 등록 실패로 제외 {}", id, missing)
        val regions = spec.regions.filter { it.name !in missing }

        transaction {
            connection.prepareStatement(
                """INSERT INTO filter_settings (id, description, min_households, min_pyeong, max_pyeong)
                   VALUES (?, ?, ?, ?, ?)
                   ON CONFLICT(id) DO UPDATE SET description = excluded.description,
                     min_households = excluded.min_households,
                     min_pyeong = excluded.min_pyeong, max_pyeong = excluded.max_pyeong""".trimIndent()
            ).use { ps ->
                ps.setString(1, id)
                ps.setString(2, spec.description)
                ps.setInt(3, spec.minHouseholds)
                ps.setInt(4, minPyeong)
                ps.setInt(5, maxPyeong)
                ps.executeUpdate()
            }

            connection.prepareStatement(
                """INSERT INTO complexes (complex_no, cortar_no, name, households, approved_year, updated_at)
                   VALUES (?, ?, ?, ?, ?, ?)
                   ON CONFLICT(complex_no) DO UPDATE SET cortar_no = excluded.cortar_no, name = excluded.name,
                     households = COALESCE(excluded.households, complexes.households),
                     approved_year = COALESCE(excluded.approved_year, complexes.approved_year),
                     updated_at = excluded.updated_at""".trimIndent()
            ).use { ps ->
                for (region in regions) for (c in region.complexes) {
                    ps.setString(1, c.no)
                    ps.setString(2, region.cortarNo)
                    ps.setString(3, c.name)
                    if (c.households > 0) ps.setInt(4, c.households) else ps.setNull(4, Types.INTEGER)
                    ps.setString(5, c.approvedYear.ifBlank { null })
                    ps.setString(6, now())
                    ps.executeUpdate()
                }
            }

            // 대상 파일이 이 필터의 단지 목록 기준이다. 파일에서 빠진 단지는 필터에서도 뺀다(매물 이력은 남는다).
            connection.prepareStatement("DELETE FROM filter_setting_complexes WHERE filter_setting_id = ?").use { ps ->
                ps.setString(1, id)
                ps.executeUpdate()
            }
            connection.prepareStatement(
                "INSERT OR IGNORE INTO filter_setting_complexes (filter_setting_id, complex_no) VALUES (?, ?)"
            ).use { ps ->
                for (region in regions) for (c in region.complexes) {
                    ps.setString(1, id)
                    ps.setString(2, c.no)
                    ps.executeUpdate()
                }
            }
        }
        log.info("필터 {} 동기화 완료 (지역 {}개, 단지 {}개)", id, regions.size, regions.sumOf { it.complexes.size })
    }

    @Synchronized
    override fun loadFilterTargets(id: String): TargetSpec? {
        val setting = connection.prepareStatement(
            "SELECT description, COALESCE(min_households, 0) FROM filter_settings WHERE id = ? AND enabled = 1"
        ).use { ps ->
            ps.setString(1, id)
            ps.executeQuery().use { if (it.next()) it.getString(1).orEmpty() to it.getInt(2) else null }
        } ?: return null

        registerAllComplexRegions(id)

        val rows = connection.prepareStatement(
            """SELECT r.cortar_no, r.name AS region_name, c.complex_no, c.name, c.households, c.approved_year
               FROM v_filter_targets t
               JOIN complexes c ON c.complex_no = t.complex_no
               JOIN regions r ON r.cortar_no = t.cortar_no
               WHERE t.filter_setting_id = ?
               ORDER BY r.name, c.households DESC""".trimIndent()
        ).use { ps ->
            ps.setString(1, id)
            ps.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        add(
                            Triple(
                                rs.getString("cortar_no"),
                                rs.getString("region_name"),
                                TargetComplex(
                                    no = rs.getString("complex_no"),
                                    name = rs.getString("name"),
                                    households = rs.getInt("households"),
                                    approvedYear = rs.getString("approved_year").orEmpty(),
                                )
                            )
                        )
                    }
                }
            }
        }

        val regions = rows.groupBy { it.first to it.second }.map { (key, items) ->
            TargetRegion(name = key.second, cortarNo = key.first, complexes = items.map { it.third })
        }
        registerRegions(regions.associate { it.name to it.cortarNo })
        return TargetSpec(description = setting.first, minHouseholds = setting.second, regions = regions)
    }

    /** 동 전체 선택(all_complexes=1)인데 단지가 하나도 없는 동은 네이버 단지 목록으로 채운다. */
    private fun registerAllComplexRegions(id: String) {
        val emptyRegions = connection.prepareStatement(
            """SELECT r.cortar_no FROM filter_setting_regions r
               WHERE r.filter_setting_id = ? AND r.all_complexes = 1
                 AND NOT EXISTS (SELECT 1 FROM complexes c WHERE c.cortar_no = r.cortar_no)""".trimIndent()
        ).use { ps ->
            ps.setString(1, id)
            ps.executeQuery().use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
        }
        for (cortarNo in emptyRegions) {
            val complexes = runCatching { naverService.listApartmentComplexes(cortarNo) }
                .onFailure { log.warn("단지 목록 자동 등록 실패 (cortarNo={}): {}", cortarNo, it.message) }
                .getOrNull() ?: continue
            transaction {
                complexes.filterNot { isExcludedComplex(it.hscpNm) }.forEach { ensureComplex(it.hscpNo, cortarNo, it.hscpNm) }
            }
            log.info("동 전체 선택 단지 자동 등록: {} → {}개", cortarNo, complexes.size)
        }
    }

    private fun PreparedStatement.setNullableLong(index: Int, value: Long?) =
        if (value == null) setNull(index, Types.INTEGER) else setLong(index, value)

    private fun PreparedStatement.setNullableInt(index: Int, value: Int?) =
        if (value == null) setNull(index, Types.INTEGER) else setInt(index, value)

    private companion object {
        const val UPSERT_LISTING = """
            INSERT INTO listings (entity_id, article_no, complex_no, same_addr_hash, building_name, title,
              feature_desc, tags, price, floor, area_supply_sqm, area_exclusive_sqm, pyeong, url, status,
              miss_count, first_seen_at, last_seen_at, status_changed_at, off_market_at, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(entity_id) DO UPDATE SET
              article_no = excluded.article_no, complex_no = excluded.complex_no,
              same_addr_hash = excluded.same_addr_hash, building_name = excluded.building_name,
              title = excluded.title, feature_desc = excluded.feature_desc, tags = excluded.tags,
              price = excluded.price, floor = excluded.floor, area_supply_sqm = excluded.area_supply_sqm,
              area_exclusive_sqm = excluded.area_exclusive_sqm, pyeong = excluded.pyeong, url = excluded.url,
              status = excluded.status, miss_count = excluded.miss_count, first_seen_at = excluded.first_seen_at,
              last_seen_at = excluded.last_seen_at, status_changed_at = excluded.status_changed_at,
              off_market_at = excluded.off_market_at, updated_at = excluded.updated_at
        """
        const val INSERT_PRICE_HISTORY =
            "INSERT INTO listing_price_history (entity_id, price, observed_at, run_id) VALUES (?, ?, ?, ?)"
        const val INSERT_STATUS_HISTORY =
            "INSERT INTO listing_status_history (entity_id, from_status, to_status, changed_at, run_id) VALUES (?, ?, ?, ?, ?)"
    }
}
