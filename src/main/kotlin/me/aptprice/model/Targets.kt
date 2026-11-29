package me.aptprice.model

/** 수집 대상 단지 목록. 리소스 JSON(targets 폴더의 *-500.json 등) 또는 DB(filter_settings)에서 온다. */
data class TargetSpec(
    val description: String = "",
    val minHouseholds: Int = 0,
    val regions: List<TargetRegion> = emptyList(),
)

data class TargetRegion(
    val name: String = "",
    val cortarNo: String = "",
    val complexes: List<TargetComplex> = emptyList(),
)

data class TargetComplex(
    val no: String = "",
    val name: String = "",
    val households: Int = 0,
    val approvedYear: String = "",
)
