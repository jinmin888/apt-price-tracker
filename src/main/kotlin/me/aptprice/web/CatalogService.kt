package me.aptprice.web

import me.aptprice.repository.SqliteDataRepository
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Service
import java.sql.Connection
import java.sql.ResultSet

/** 웹 화면(지역·단지·매물 조회)용 쿼리. 웹 모드(web.enabled=true, storage.type=sqlite)에서만 뜬다. */
@Service
@ConditionalOnProperty(name = ["web.enabled"], havingValue = "true")
class CatalogService(
    private val db: SqliteDataRepository,
    /** 1층 매물은 원래 싸게 나오므로 중앙값 대비 %에 이만큼(%p) 더한다. 예: 1층 −22% → −12% */
    @Value("\${web.first-floor-adjust-pct:10}") private val firstFloorAdjustPct: Double = 10.0,
) {

    // ------------------------------------------------------------------ 지역

    data class RegionRow(
        val cortarNo: String, val sido: String, val sigungu: String, val dong: String, val name: String,
        val complexCount: Int, val listingCount: Int, val lastFetchedAt: String?,
    )

    fun regions(sido: String?, sigungu: String?): List<RegionRow> = db.withConnection { c ->
        val where = Where().eq("r.sido", sido).eq("r.sigungu", sigungu)
        c.query(
            """
            SELECT r.cortar_no, r.sido, r.sigungu, r.dong, r.name,
                   (SELECT COUNT(*) FROM complexes x WHERE x.cortar_no = r.cortar_no) AS complex_count,
                   (SELECT COUNT(*) FROM listings l JOIN complexes x ON x.complex_no = l.complex_no
                     WHERE x.cortar_no = r.cortar_no AND l.status IN ('ACTIVE','RELISTED')) AS listing_count,
                   (SELECT MAX(cr.finished_at) FROM run_regions rr JOIN collection_runs cr ON cr.id = rr.run_id
                     WHERE rr.cortar_no = r.cortar_no AND rr.result = 'OK') AS last_fetched_at
            FROM regions r ${where.sql}
            ORDER BY r.sido, r.sigungu, r.dong
            """.trimIndent(), where.args,
        ) {
            RegionRow(
                it.getString(1), it.getString(2), it.getString(3), it.getString(4), it.getString(5),
                it.getInt(6), it.getInt(7), it.getString(8),
            )
        }
    }

    /** 단지가 하나도 없는 동만 지운다. */
    fun deleteRegion(cortarNo: String): Boolean = db.withConnection { c ->
        val complexes = c.query("SELECT COUNT(*) FROM complexes WHERE cortar_no = ?", listOf(cortarNo)) { it.getInt(1) }.single()
        if (complexes > 0) return@withConnection false
        c.update("DELETE FROM filter_setting_regions WHERE cortar_no = ?", listOf(cortarNo))
        c.update("DELETE FROM run_regions WHERE cortar_no = ?", listOf(cortarNo))
        c.update("DELETE FROM regions WHERE cortar_no = ?", listOf(cortarNo)) > 0
    }

    // ------------------------------------------------------------------ 단지

    data class ComplexRow(
        val complexNo: String, val name: String, val cortarNo: String, val regionName: String,
        val sido: String, val sigungu: String, val dong: String,
        val households: Int?, val approvedYear: String?, val listingCount: Int, val minPrice: Long?,
    )

    fun complexes(sido: String?, sigungu: String?, cortarNo: String?, q: String?, minHouseholds: Int?): List<ComplexRow> =
        db.withConnection { c ->
            val where = Where().eq("r.sido", sido).eq("r.sigungu", sigungu).eq("r.cortar_no", cortarNo)
                .like("c.name", q).min("c.households", minHouseholds)
            c.query(
                """
                SELECT c.complex_no, c.name, r.cortar_no, r.name, r.sido, r.sigungu, r.dong,
                       c.households, c.approved_year,
                       COUNT(l.entity_id) AS listing_count, MIN(l.price) AS min_price
                FROM complexes c
                JOIN regions r ON r.cortar_no = c.cortar_no
                LEFT JOIN listings l ON l.complex_no = c.complex_no AND l.status IN ('ACTIVE','RELISTED')
                ${where.sql}
                GROUP BY c.complex_no
                ORDER BY r.sido, r.sigungu, r.dong, c.households IS NULL, c.households DESC, c.name
                """.trimIndent(), where.args,
            ) {
                ComplexRow(
                    it.getString(1), it.getString(2), it.getString(3), it.getString(4), it.getString(5),
                    it.getString(6), it.getString(7), it.getNullableInt(8), it.getString(9), it.getInt(10),
                    it.getNullableLong(11),
                )
            }
        }

    /** 매물이 없고 어떤 필터에도 없는 단지만 지운다. */
    fun deleteComplex(complexNo: String): Boolean = db.withConnection { c ->
        val used = c.query(
            """SELECT (SELECT COUNT(*) FROM listings WHERE complex_no = ?)
                    + (SELECT COUNT(*) FROM filter_setting_complexes WHERE complex_no = ?)
                    + (SELECT COUNT(*) FROM trades WHERE complex_no = ?)""",
            listOf(complexNo, complexNo, complexNo),
        ) { it.getInt(1) }.single()
        if (used > 0) return@withConnection false
        c.update("DELETE FROM complexes WHERE complex_no = ?", listOf(complexNo)) > 0
    }

    /** 수집 대상: 조건에 맞는 단지를 동별로 묶는다. complexNos가 있으면 그 단지만. */
    data class FetchTarget(val cortarNo: String, val regionName: String, val complexNos: Set<String>)

    fun fetchTargets(sido: String?, sigungu: String?, cortarNo: String?, complexNos: Set<String>): List<FetchTarget> =
        db.withConnection { c ->
            val where = Where().eq("r.sido", sido).eq("r.sigungu", sigungu).eq("r.cortar_no", cortarNo).inSet("c.complex_no", complexNos)
            c.query(
                """SELECT r.cortar_no, r.name, c.complex_no FROM complexes c
                   JOIN regions r ON r.cortar_no = c.cortar_no ${where.sql}
                   ORDER BY r.name, c.complex_no""".trimIndent(), where.args,
            ) { Triple(it.getString(1), it.getString(2), it.getString(3)) }
        }.groupBy { it.first to it.second }
            .map { (key, rows) -> FetchTarget(key.first, key.second, rows.map { it.third }.toSet()) }

    /** 세대수·사용승인을 불러올 단지. onlyMissing 이면 세대수가 비어 있는 단지만. */
    fun detailTargets(sido: String?, sigungu: String?, cortarNo: String?, onlyMissing: Boolean): List<FetchTarget> =
        db.withConnection { c ->
            val where = Where().eq("r.sido", sido).eq("r.sigungu", sigungu).eq("r.cortar_no", cortarNo)
            if (onlyMissing) where.raw("c.households IS NULL")
            c.query(
                """SELECT r.cortar_no, r.name, c.complex_no FROM complexes c
                   JOIN regions r ON r.cortar_no = c.cortar_no ${where.sql}
                   ORDER BY r.name, c.complex_no""".trimIndent(), where.args,
            ) { Triple(it.getString(1), it.getString(2), it.getString(3)) }
        }.groupBy { it.first to it.second }
            .map { (key, rows) -> FetchTarget(key.first, key.second, rows.map { it.third }.toSet()) }

    // ------------------------------------------------------------------ 매물

    data class ListingQuery(
        val sido: String? = null, val sigungu: String? = null, val cortarNo: String? = null, val complexNo: String? = null,
        val status: String? = "LIVE", val minPyeong: Int? = null, val maxPyeong: Int? = null,
        val minPrice: Long? = null, val maxPrice: Long? = null, val bargainOnly: Boolean = false,
        val sort: String = "price", val limit: Int = 200, val offset: Int = 0,
    )

    data class ListingRow(
        val entityId: String, val complexNo: String, val complexName: String, val regionName: String,
        val buildingName: String, val floor: String, val pyeong: Int, val exclusiveSqm: Double,
        val price: Long, val medianPrice: Long?, val medianPeers: Int?,
        /** 화면·급매 판정에 쓰는 값 = rawDiffPct + floorAdjustPct */
        val diffPct: Double?, val rawDiffPct: Double?, val floorAdjustPct: Double,
        val firstPrice: Long?, val status: String, val firstSeenAt: String, val lastSeenAt: String,
        val featureDesc: String, val url: String,
    )

    data class ListingPage(val total: Int, val rows: List<ListingRow>)

    /**
     * 매물 조회. 중앙값은 같은 단지 + 같은 평형(전용면적 반올림)의 판매중 매물 기준이고,
     * 3건 이상일 때만 계산한다. 1층(층 표기 "1/전체층")은 firstFloorAdjustPct 만큼 더해 보정한다.
     * bargainOnly 는 보정한 값이 −10% 이하인 매물.
     */
    fun listings(q: ListingQuery): ListingPage = db.withConnection { c ->
        // 설정값(숫자)만 SQL에 넣는다. "저/25" 같은 층 구간 표기는 1층으로 보지 않는다.
        val floorAdj = "(CASE WHEN l.floor LIKE '1/%' THEN ${firstFloorAdjustPct} ELSE 0 END)"
        val rawPct = "((l.price - m.median_price) * 100.0 / m.median_price)"
        val where = Where().eq("r.sido", q.sido).eq("r.sigungu", q.sigungu).eq("r.cortar_no", q.cortarNo)
            .eq("l.complex_no", q.complexNo).min("l.pyeong", q.minPyeong).max("l.pyeong", q.maxPyeong)
            .minLong("l.price", q.minPrice).maxLong("l.price", q.maxPrice)
        when (q.status) {
            null, "", "ALL" -> Unit
            "LIVE" -> where.raw("l.status IN ('ACTIVE','RELISTED')")
            else -> where.eq("l.status", q.status)
        }
        if (q.bargainOnly) where.raw("m.median_price IS NOT NULL AND $rawPct + $floorAdj <= -10")

        val orderBy = when (q.sort) {
            "pct" -> "diff_pct IS NULL, diff_pct, l.price"
            "recent" -> "l.first_seen_at DESC, l.price"
            "price_desc" -> "l.price DESC"
            else -> "l.price, l.entity_id"
        }
        val base = """
            WITH live AS (
              SELECT complex_no, ROUND(area_exclusive_sqm) AS sqm, price
              FROM listings WHERE status IN ('ACTIVE','RELISTED')
            ), ranked AS (
              SELECT complex_no, sqm, price,
                     ROW_NUMBER() OVER (PARTITION BY complex_no, sqm ORDER BY price) AS rn,
                     COUNT(*) OVER (PARTITION BY complex_no, sqm) AS n
              FROM live
            ), m AS (
              SELECT complex_no, sqm, n, AVG(price) AS median_price
              FROM ranked WHERE n >= 3 AND rn IN ((n + 1) / 2, (n + 2) / 2)
              GROUP BY complex_no, sqm
            ), fp AS (
              SELECT h.entity_id, h.price AS first_price FROM listing_price_history h
              WHERE h.id = (SELECT MIN(id) FROM listing_price_history WHERE entity_id = h.entity_id)
            )
            SELECT l.entity_id, l.complex_no, c.name AS complex_name, r.name AS region_name,
                   l.building_name, l.floor, l.pyeong, l.area_exclusive_sqm, l.price,
                   m.median_price, m.n,
                   CASE WHEN m.median_price IS NULL THEN NULL ELSE ROUND($rawPct, 1) END AS raw_diff_pct,
                   $floorAdj AS floor_adj,
                   CASE WHEN m.median_price IS NULL THEN NULL ELSE ROUND($rawPct + $floorAdj, 1) END AS diff_pct,
                   fp.first_price, l.status, l.first_seen_at, l.last_seen_at, l.feature_desc, l.url
            FROM listings l
            JOIN complexes c ON c.complex_no = l.complex_no
            JOIN regions r ON r.cortar_no = c.cortar_no
            LEFT JOIN m ON m.complex_no = l.complex_no AND m.sqm = ROUND(l.area_exclusive_sqm)
            LEFT JOIN fp ON fp.entity_id = l.entity_id
            ${where.sql}
        """.trimIndent()

        val total = c.query("SELECT COUNT(*) FROM ($base)", where.args) { it.getInt(1) }.single()
        val limit = q.limit.coerceIn(1, 1000)
        val rows = c.query("$base ORDER BY $orderBy LIMIT $limit OFFSET ${q.offset.coerceAtLeast(0)}", where.args) {
            ListingRow(
                entityId = it.getString("entity_id"),
                complexNo = it.getString("complex_no"),
                complexName = it.getString("complex_name"),
                regionName = it.getString("region_name"),
                buildingName = it.getString("building_name").orEmpty(),
                floor = it.getString("floor").orEmpty(),
                pyeong = it.getInt("pyeong"),
                exclusiveSqm = it.getDouble("area_exclusive_sqm"),
                price = it.getLong("price"),
                medianPrice = it.getNullableDouble("median_price")?.toLong(),
                medianPeers = it.getNullableInt("n"),
                diffPct = it.getNullableDouble("diff_pct"),
                rawDiffPct = it.getNullableDouble("raw_diff_pct"),
                floorAdjustPct = it.getDouble("floor_adj"),
                firstPrice = it.getNullableLong("first_price"),
                status = it.getString("status"),
                firstSeenAt = it.getString("first_seen_at"),
                lastSeenAt = it.getString("last_seen_at"),
                featureDesc = it.getString("feature_desc").orEmpty(),
                url = it.getString("url").orEmpty(),
            )
        }
        ListingPage(total, rows)
    }

    // ------------------------------------------------------------------ 실행 기록

    data class RunRow(
        val id: Long, val runner: String, val startedAt: String, val finishedAt: String?, val result: String,
        val newVisible: Int?, val candidateChanged: Int?, val offMarketChanged: Int?, val relistedChanged: Int?,
    )

    fun recentRuns(limit: Int = 10): List<RunRow> = db.withConnection { c ->
        c.query(
            """SELECT id, runner, started_at, finished_at, result, new_visible, candidate_changed,
                      off_market_changed, relisted_changed
               FROM collection_runs ORDER BY id DESC LIMIT ?""", listOf(limit),
        ) {
            RunRow(
                it.getLong(1), it.getString(2), it.getString(3), it.getString(4), it.getString(5),
                it.getNullableInt(6), it.getNullableInt(7), it.getNullableInt(8), it.getNullableInt(9),
            )
        }
    }

    // ------------------------------------------------------------------ SQL 도우미

    /** 빈 값은 조건에서 빼는 WHERE 빌더. 값은 모두 바인딩 파라미터로 넘긴다. */
    private class Where {
        private val parts = mutableListOf<String>()
        val args = mutableListOf<Any>()
        val sql: String get() = if (parts.isEmpty()) "" else "WHERE " + parts.joinToString(" AND ")

        fun eq(col: String, v: String?) = apply { if (!v.isNullOrBlank()) { parts += "$col = ?"; args += v } }
        fun like(col: String, v: String?) = apply { if (!v.isNullOrBlank()) { parts += "$col LIKE ?"; args += "%${v.trim()}%" } }
        fun min(col: String, v: Int?) = apply { if (v != null) { parts += "$col >= ?"; args += v } }
        fun max(col: String, v: Int?) = apply { if (v != null) { parts += "$col <= ?"; args += v } }
        fun minLong(col: String, v: Long?) = apply { if (v != null) { parts += "$col >= ?"; args += v } }
        fun maxLong(col: String, v: Long?) = apply { if (v != null) { parts += "$col <= ?"; args += v } }
        fun inSet(col: String, v: Set<String>) = apply {
            if (v.isNotEmpty()) { parts += "$col IN (${v.joinToString(",") { "?" }})"; args.addAll(v) }
        }
        fun raw(cond: String) = apply { parts += cond }
    }

    private fun <T> Connection.query(sql: String, args: List<Any>, map: (ResultSet) -> T): List<T> =
        prepareStatement(sql).use { ps ->
            args.forEachIndexed { i, a -> ps.setObject(i + 1, a) }
            ps.executeQuery().use { rs -> buildList { while (rs.next()) add(map(rs)) } }
        }

    private fun Connection.update(sql: String, args: List<Any>): Int =
        prepareStatement(sql).use { ps ->
            args.forEachIndexed { i, a -> ps.setObject(i + 1, a) }
            ps.executeUpdate()
        }

    private fun ResultSet.getNullableInt(i: Int): Int? = getInt(i).takeUnless { wasNull() }
    private fun ResultSet.getNullableInt(col: String): Int? = getInt(col).takeUnless { wasNull() }
    private fun ResultSet.getNullableLong(i: Int): Long? = getLong(i).takeUnless { wasNull() }
    private fun ResultSet.getNullableLong(col: String): Long? = getLong(col).takeUnless { wasNull() }
    private fun ResultSet.getNullableDouble(col: String): Double? = getDouble(col).takeUnless { wasNull() }
}
