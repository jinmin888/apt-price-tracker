package me.aptprice.repository

import me.aptprice.model.Listing
import me.aptprice.model.TargetSpec

/**
 * 매물 저장소. storage.type 으로 구현을 고른다.
 *  - json   (기본): data/apt-listings*.json 파일 ([FileDataRepository])
 *  - sqlite        : data/aptprice.db ([SqliteDataRepository]) + 대시보드용 JSON 내보내기
 *
 * 아래 default 메서드는 JSON 저장소에서는 아무것도 하지 않는다.
 */
interface ListingRepository {
    fun loadAll(): Map<String, Listing>
    fun saveAll(listings: List<Listing>)
    fun loadRunProgress(): RunProgress?
    fun saveRunProgress(progress: RunProgress)

    /**
     * 이번 실행에서 쓰는 지역 이름 → 법정동 코드.
     * DB 저장소는 처음 보는 동을 네이버 지역 API로 자동 등록하고, loadAll() 결과의 regionName을 이 이름으로 맞춘다
     * (ListingStatusMerger가 regionName으로 성공 지역을 판단하기 때문).
     * @return 등록에 실패한 지역 이름
     */
    fun registerRegions(regions: Map<String, String>): Set<String> = emptySet()

    fun startRun(runner: String, filterSettingId: String? = null) {}
    fun recordRegionResult(regionName: String, result: RegionResult, listingCount: Int? = null, message: String? = null) {}
    fun finishRun(result: RunResult, stats: RunStats? = null) {}

    /** filter_settings 테이블을 쓸 수 있는지. */
    val supportsFilterSettings: Boolean get() = false

    /** 대상 파일 내용을 filter_settings / filter_setting_complexes 로 반영한다. 파일이 그 필터의 단지 목록 기준이다. */
    fun syncFilterSetting(id: String, spec: TargetSpec, minPyeong: Int, maxPyeong: Int) {}

    /** v_filter_targets 기준 수집 대상. 동 전체 선택(all_complexes=1)된 동의 단지는 필요하면 자동 등록한다. */
    fun loadFilterTargets(id: String): TargetSpec? = null
}

enum class RegionResult { OK, BLOCKED, FAILED }

enum class RunResult { OK, PARTIAL, ABUSE_STOPPED, FAILED }

data class RunStats(
    val newVisible: Int,
    val candidateChanged: Int,
    val offMarketChanged: Int,
    val relistedChanged: Int,
)

data class RunProgress(
    val nextStartRegionOffset: Int = 0,
    val totalRegions: Int = 0,
    val lastRunAt: String = "",
    val lastRegionName: String = "",
    val reason: String = "UNKNOWN",
    val blockedRegionName: String? = null,
)
