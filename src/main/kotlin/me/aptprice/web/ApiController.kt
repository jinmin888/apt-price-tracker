package me.aptprice.web

import me.aptprice.repository.SqliteDataRepository
import me.aptprice.service.AbuseBlockedException
import me.aptprice.service.NaverService
import me.aptprice.service.RegionFetchFailedException
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/** 웹 화면 API. 실행: ./gradlew bootRun --args='--spring.profiles.active=web' → http://localhost:8090 */
@RestController
@RequestMapping("/api")
@ConditionalOnProperty(name = ["web.enabled"], havingValue = "true")
class ApiController(
    private val catalog: CatalogService,
    private val db: SqliteDataRepository,
    private val naver: NaverService,
    private val jobs: FetchJobService,
) {
    data class Message(val message: String)

    // ---------------------------------------------------------------- 지역 관리

    /** 네이버 지역 트리 탐색: parent 없으면 시도 목록. */
    @GetMapping("/naver/regions")
    fun naverRegions(@RequestParam(defaultValue = "0000000000") parent: String) = naver.listSubRegions(parent)

    @GetMapping("/regions")
    fun regions(@RequestParam(required = false) sido: String?, @RequestParam(required = false) sigungu: String?) =
        catalog.regions(sido, sigungu)

    data class AddRegions(val cortarNos: List<String> = emptyList(), val importComplexes: Boolean = true)

    data class AddRegionsResult(val added: List<String>, val failed: List<String>, val complexesAdded: Int)

    @PostMapping("/regions")
    fun addRegions(@RequestBody body: AddRegions): AddRegionsResult {
        require(body.cortarNos.isNotEmpty()) { "등록할 동을 고르세요" }
        val added = mutableListOf<String>()
        val failed = mutableListOf<String>()
        var complexes = 0
        for (code in body.cortarNos.distinct()) {
            require(code.matches(Regex("\\d{10}")) && !code.endsWith("00000")) { "동 코드가 아닙니다: $code" }
            if (db.registerRegion(code)) {
                added += code
                if (body.importComplexes) complexes += db.importComplexesFromNaver(code)
            } else {
                failed += code
            }
        }
        return AddRegionsResult(added, failed, complexes)
    }

    @DeleteMapping("/regions/{cortarNo}")
    fun deleteRegion(@PathVariable cortarNo: String): ResponseEntity<Message> =
        if (catalog.deleteRegion(cortarNo)) ResponseEntity.ok(Message("삭제했습니다"))
        else ResponseEntity.status(HttpStatus.CONFLICT).body(Message("단지가 등록된 동은 지울 수 없습니다. 단지를 먼저 지우세요."))

    // ---------------------------------------------------------------- 단지 관리

    @GetMapping("/complexes")
    fun complexes(
        @RequestParam(required = false) sido: String?,
        @RequestParam(required = false) sigungu: String?,
        @RequestParam(required = false) cortarNo: String?,
        @RequestParam(required = false) q: String?,
        @RequestParam(required = false) minHouseholds: Int?,
    ) = catalog.complexes(sido, sigungu, cortarNo, q, minHouseholds)

    data class ImportResult(val added: Int)

    @PostMapping("/regions/{cortarNo}/complexes/import")
    fun importComplexes(@PathVariable cortarNo: String) = ImportResult(db.importComplexesFromNaver(cortarNo))

    /** 세대수·사용승인 불러오기(백그라운드 작업). 진행 상황은 GET /api/fetch 로 본다. */
    @PostMapping("/complexes/details")
    fun loadComplexDetails(@RequestBody request: FetchJobService.DetailRequest) = jobs.startDetails(request)

    @DeleteMapping("/complexes/{complexNo}")
    fun deleteComplex(@PathVariable complexNo: String): ResponseEntity<Message> =
        if (catalog.deleteComplex(complexNo)) ResponseEntity.ok(Message("삭제했습니다"))
        else ResponseEntity.status(HttpStatus.CONFLICT).body(Message("매물이나 수집 필터가 있는 단지는 지울 수 없습니다."))

    // ---------------------------------------------------------------- 매물 수집

    @PostMapping("/fetch")
    fun startFetch(@RequestBody request: FetchJobService.FetchRequest) = jobs.start(request)

    @GetMapping("/fetch")
    fun fetchStatus(): ResponseEntity<FetchJobService.JobState> =
        jobs.current()?.let { ResponseEntity.ok(it) } ?: ResponseEntity.noContent().build()

    @PostMapping("/fetch/cancel")
    fun cancelFetch() = Message(if (jobs.cancel()) "현재 동을 마치면 멈춥니다" else "진행 중인 수집이 없습니다")

    @GetMapping("/runs")
    fun runs() = catalog.recentRuns()

    // ---------------------------------------------------------------- 매물 조회

    @GetMapping("/listings")
    fun listings(
        @RequestParam(required = false) sido: String?,
        @RequestParam(required = false) sigungu: String?,
        @RequestParam(required = false) cortarNo: String?,
        @RequestParam(required = false) complexNo: String?,
        @RequestParam(defaultValue = "LIVE") status: String,
        @RequestParam(required = false) minPyeong: Int?,
        @RequestParam(required = false) maxPyeong: Int?,
        @RequestParam(required = false) minPrice: Long?,
        @RequestParam(required = false) maxPrice: Long?,
        @RequestParam(defaultValue = "false") bargainOnly: Boolean,
        @RequestParam(defaultValue = "price") sort: String,
        @RequestParam(defaultValue = "100") limit: Int,
        @RequestParam(defaultValue = "0") offset: Int,
    ) = catalog.listings(
        CatalogService.ListingQuery(
            sido, sigungu, cortarNo, complexNo, status, minPyeong, maxPyeong, minPrice, maxPrice, bargainOnly, sort, limit, offset,
        )
    )

    // ---------------------------------------------------------------- 오류

    @ExceptionHandler(IllegalArgumentException::class)
    fun badRequest(e: IllegalArgumentException) = ResponseEntity.badRequest().body(Message(e.message ?: "잘못된 요청입니다"))

    @ExceptionHandler(IllegalStateException::class)
    fun conflict(e: IllegalStateException) = ResponseEntity.status(HttpStatus.CONFLICT).body(Message(e.message ?: "처리할 수 없는 상태입니다"))

    @ExceptionHandler(AbuseBlockedException::class, RegionFetchFailedException::class)
    fun upstream(e: RuntimeException) =
        ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(Message("네이버 조회 실패: ${e.message}"))
}
