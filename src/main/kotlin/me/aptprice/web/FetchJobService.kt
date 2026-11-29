package me.aptprice.web

import jakarta.annotation.PreDestroy
import me.aptprice.model.Listing
import me.aptprice.repository.RegionResult
import me.aptprice.repository.RunResult
import me.aptprice.repository.RunStats
import me.aptprice.repository.SqliteDataRepository
import me.aptprice.service.AbuseBlockedException
import me.aptprice.service.BrowserArticleFetcher
import me.aptprice.service.NaverService
import me.aptprice.service.RegionFetchFailedException
import me.aptprice.util.ListingStatusMerger
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Service
import java.time.LocalDateTime
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * 웹 화면의 "매물 수집" 버튼. 한 번에 한 작업만 돌린다(네이버 차단 위험 때문에 병렬 수집은 하지 않는다).
 * 동마다 Chrome으로 매물을 받고, 끝나면 기존 매물과 병합해 SQLite에 저장한다. 이 작업은 JSON 파일을 쓰지 않는다.
 */
@Service
@ConditionalOnProperty(name = ["web.enabled"], havingValue = "true")
class FetchJobService(
    private val catalog: CatalogService,
    private val db: SqliteDataRepository,
    private val naverService: NaverService,
    private val browser: BrowserArticleFetcher,
    @Value("\${targets.off-market-confirm-miss-count:3}") private val offMarketConfirmMissCount: Int,
    @Value("\${targets.region-delay-min-ms:5000}") private val regionDelayMinMs: Long,
    @Value("\${targets.region-delay-max-ms:9000}") private val regionDelayMaxMs: Long,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "fetch-job").apply { isDaemon = true } }
    private val ids = AtomicLong()
    private val random = Random(System.currentTimeMillis())

    data class FetchRequest(
        val sido: String? = null,
        val sigungu: String? = null,
        val cortarNo: String? = null,
        val complexNos: List<String> = emptyList(),
        val minPyeong: Int = 20,
        val maxPyeong: Int = 39,
    )

    data class RegionProgress(val regionName: String, val complexCount: Int, var result: String = "WAITING", var listings: Int = 0, var message: String? = null)

    data class DetailRequest(
        val sido: String? = null,
        val sigungu: String? = null,
        val cortarNo: String? = null,
        val onlyMissing: Boolean = true,
    )

    data class JobState(
        val id: Long,
        val kind: String,                              // LISTINGS(매물 수집) | DETAILS(세대수·사용승인)
        val request: Any,
        val startedAt: String,
        val regions: List<RegionProgress>,
        @Volatile var status: String = "RUNNING",      // RUNNING | DONE | PARTIAL | BLOCKED | FAILED | CANCELLED
        @Volatile var current: String? = null,
        @Volatile var finishedAt: String? = null,
        @Volatile var message: String? = null,
        @Volatile var stats: RunStats? = null,
        @Volatile var saved: Int = 0,
    ) {
        val doneRegions: Int get() = regions.count { it.result != "WAITING" && it.result != "RUNNING" }
    }

    @Volatile private var job: JobState? = null
    @Volatile private var cancelRequested = false

    fun current(): JobState? = job

    @Synchronized
    fun start(request: FetchRequest): JobState {
        job?.let { if (it.status == "RUNNING") throw IllegalStateException("이미 수집 중입니다 (작업 #${it.id})") }
        require(request.minPyeong <= request.maxPyeong) { "최소 평형이 최대 평형보다 큽니다" }
        val targets = catalog.fetchTargets(request.sido, request.sigungu, request.cortarNo, request.complexNos.toSet())
        require(targets.isNotEmpty()) { "조건에 맞는 단지가 없습니다. 단지 관리에서 먼저 단지를 불러오세요." }

        val state = JobState(
            id = ids.incrementAndGet(),
            kind = "LISTINGS",
            request = request,
            startedAt = LocalDateTime.now().toString(),
            regions = targets.map { RegionProgress(it.regionName, it.complexNos.size) },
        )
        job = state
        cancelRequested = false
        executor.submit { run(state, targets) }
        return state
    }

    /** 세대수·사용승인 불러오기. 단지마다 Chrome으로 fin.land 단지 정보를 받는다(단지당 약 3초). */
    @Synchronized
    fun startDetails(request: DetailRequest): JobState {
        job?.let { if (it.status == "RUNNING") throw IllegalStateException("이미 다른 작업이 진행 중입니다 (작업 #${it.id})") }
        val targets = catalog.detailTargets(request.sido, request.sigungu, request.cortarNo, request.onlyMissing)
        require(targets.isNotEmpty()) {
            if (request.onlyMissing) "세대수가 비어 있는 단지가 없습니다." else "조건에 맞는 단지가 없습니다."
        }
        val state = JobState(
            id = ids.incrementAndGet(),
            kind = "DETAILS",
            request = request,
            startedAt = LocalDateTime.now().toString(),
            regions = targets.map { RegionProgress(it.regionName, it.complexNos.size) },
        )
        job = state
        cancelRequested = false
        executor.submit { runDetails(state, targets) }
        return state
    }

    private fun runDetails(state: JobState, targets: List<CatalogService.FetchTarget>) {
        var blocked = false
        var updatedTotal = 0
        var removedTotal = 0
        try {
            loop@ for ((index, target) in targets.withIndex()) {
                val progress = state.regions[index]
                progress.result = "RUNNING"
                state.current = target.regionName
                var updated = 0
                var failed = 0
                for (no in target.complexNos) {
                    if (cancelRequested) break@loop
                    try {
                        val d = browser.fetchComplexDetail(no)
                        if (db.updateComplexDetail(no, d.households, d.useApprovalDate?.take(4))) removedTotal += 1
                        updated += 1
                    } catch (e: AbuseBlockedException) {
                        progress.message = e.message
                        blocked = true
                        break
                    } catch (e: RegionFetchFailedException) {
                        failed += 1
                        progress.message = e.message
                    }
                    progress.listings = updated
                    Thread.sleep(2_000L + random.nextLong(0, 1_000))
                }
                updatedTotal += updated
                progress.listings = updated
                progress.result = when {
                    blocked -> "BLOCKED"
                    updated == 0 && failed > 0 -> "FAILED"
                    failed > 0 -> "PARTIAL"
                    else -> "OK"
                }
                if (failed > 0) progress.message = "${failed}개 단지 실패: ${progress.message}"
                if (blocked) break
            }
            state.regions.filter { it.result == "WAITING" }.forEach { it.result = "SKIPPED" }
            state.saved = updatedTotal
            state.status = when {
                cancelRequested -> "CANCELLED"
                blocked -> "BLOCKED"
                updatedTotal == 0 -> "FAILED"
                state.regions.any { it.result != "OK" } -> "PARTIAL"
                else -> "DONE"
            }
            state.message = when (state.status) {
                "BLOCKED" -> "네이버 차단이 감지돼 멈췄습니다. 30분쯤 뒤에 다시 시도하세요. 받은 정보는 저장했습니다."
                "CANCELLED" -> "중지했습니다. 그때까지 받은 정보는 저장했습니다."
                "FAILED" -> "정보를 받은 단지가 없습니다."
                else -> "단지 ${updatedTotal}개의 세대수·사용승인을 채웠습니다."
            } + if (removedTotal > 0) " 세대수 기준 미달 ${removedTotal}개는 삭제했습니다." else ""
        } catch (e: Exception) {
            log.error("단지 정보 작업 #{} 실패", state.id, e)
            state.status = "FAILED"
            state.message = e.message ?: e.javaClass.simpleName
        } finally {
            state.current = null
            state.finishedAt = LocalDateTime.now().toString()
            runCatching { browser.stop() }
        }
    }

    fun cancel(): Boolean {
        val running = job?.status == "RUNNING"
        if (running) cancelRequested = true
        return running
    }

    private fun run(state: JobState, targets: List<CatalogService.FetchTarget>) {
        val request = state.request as FetchRequest
        val now = LocalDateTime.now().toString()
        val collected = mutableListOf<Listing>()
        val successful = mutableSetOf<String>()
        var blocked = false
        db.registerRegions(targets.associate { it.regionName to it.cortarNo })
        db.startRun("WEB")
        try {
            for ((index, target) in targets.withIndex()) {
                if (cancelRequested) break
                val progress = state.regions[index]
                progress.result = "RUNNING"
                state.current = target.regionName
                try {
                    val fetched = naverService.fetchListings(target.regionName, target.cortarNo, target.complexNos)
                    val filtered = fetched.filter {
                        it.hscpNo in target.complexNos && it.pyeong in request.minPyeong..request.maxPyeong
                    }
                    collected += filtered
                    successful += target.regionName
                    progress.result = "OK"
                    progress.listings = filtered.size
                    db.recordRegionResult(target.regionName, RegionResult.OK, filtered.size)
                } catch (e: AbuseBlockedException) {
                    progress.result = "BLOCKED"
                    progress.message = e.message
                    db.recordRegionResult(target.regionName, RegionResult.BLOCKED, message = e.message)
                    blocked = true
                    break
                } catch (e: RegionFetchFailedException) {
                    progress.result = "FAILED"
                    progress.message = e.message
                    db.recordRegionResult(target.regionName, RegionResult.FAILED, message = e.message)
                }
                if (index < targets.lastIndex && !cancelRequested) Thread.sleep(randomDelayMs())
            }
            state.regions.filter { it.result == "WAITING" }.forEach { it.result = "SKIPPED" }
            state.current = null

            if (successful.isNotEmpty()) {
                val allNos = targets.flatMap { it.complexNos }.toSet()
                val oldData = db.loadAll().filterValues { it.hscpNo in allNos }
                val merged = ListingStatusMerger.merge(
                    oldData = oldData,
                    allNewListings = collected,
                    successfulRegions = successful,
                    now = now,
                    offMarketConfirmMissCount = offMarketConfirmMissCount,
                )
                db.saveAll(merged.mergedListings, exportJson = false)
                state.saved = merged.mergedListings.size
                state.stats = RunStats(merged.newVisibleCount, merged.offMarketCandidateChanged, merged.offMarketChanged, merged.relistedChanged)
            }

            state.status = when {
                cancelRequested -> "CANCELLED"
                blocked -> "BLOCKED"
                successful.isEmpty() -> "FAILED"
                successful.size < targets.size -> "PARTIAL"
                else -> "DONE"
            }
            state.message = when (state.status) {
                "BLOCKED" -> "네이버 차단이 감지돼 멈췄습니다. 30분쯤 뒤에 다시 시도하세요."
                "CANCELLED" -> "중지했습니다. 그때까지 받은 매물은 저장했습니다."
                "FAILED" -> "수집에 성공한 동이 없습니다."
                else -> null
            }
            db.finishRun(
                when (state.status) {
                    "DONE" -> RunResult.OK
                    "BLOCKED" -> RunResult.ABUSE_STOPPED
                    "FAILED" -> RunResult.FAILED
                    else -> RunResult.PARTIAL
                },
                state.stats,
            )
        } catch (e: Exception) {
            log.error("웹 수집 작업 #{} 실패", state.id, e)
            state.status = "FAILED"
            state.message = e.message ?: e.javaClass.simpleName
            db.finishRun(RunResult.FAILED, state.stats)
        } finally {
            state.current = null
            state.finishedAt = LocalDateTime.now().toString()
            // 작업이 끝나면 Chrome 창을 닫는다. 다음 수집 때 다시 연다.
            runCatching { browser.stop() }
        }
    }

    private fun randomDelayMs(): Long {
        val min = regionDelayMinMs.coerceAtLeast(0L)
        val max = regionDelayMaxMs.coerceAtLeast(min)
        return if (max == min) min else random.nextLong(min, max + 1)
    }

    @PreDestroy
    fun shutdown() {
        cancelRequested = true
        executor.shutdownNow()
    }
}
