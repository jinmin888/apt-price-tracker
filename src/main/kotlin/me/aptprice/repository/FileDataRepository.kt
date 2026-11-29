package me.aptprice.repository

import me.aptprice.model.Listing
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Repository
import tools.jackson.databind.ObjectMapper
import tools.jackson.module.kotlin.readValue
import java.nio.file.Files
import java.nio.file.Paths

/** storage.type=json(기본). 매물 전체를 data/apt-listings*.json 하나에 통째로 읽고 쓴다. */
@Repository
@ConditionalOnProperty(name = ["storage.type"], havingValue = "json", matchIfMissing = true)
class FileDataRepository(
    private val objectMapper: ObjectMapper,
    @Value("\${bot.safe.region-shard:0}") private val regionShard: Int,
) : ListingRepository {
    private val log = LoggerFactory.getLogger(javaClass)
    private fun shardSuffix(): String = if (regionShard in 1..9) "-s$regionShard" else ""
    private fun shardLabel(): String = if (regionShard in 1..9) "S$regionShard" else "ALL"
    private fun listingPath() = Paths.get("data/apt-listings${shardSuffix()}.json")
    private fun runProgressPath() = Paths.get("data/run-progress${shardSuffix()}.json")

    override fun loadAll(): Map<String, Listing> {
        val filePath = listingPath()
        if (!Files.exists(filePath)) return emptyMap()
        val list: List<Listing> = objectMapper.readValue(filePath.toFile())
        return list.associateBy { it.normalizedEntityId() }
    }

    override fun saveAll(listings: List<Listing>) {
        val filePath = listingPath()
        if (!Files.exists(filePath.parent)) Files.createDirectories(filePath.parent)
        objectMapper.writerWithDefaultPrettyPrinter().writeValue(filePath.toFile(), listings)
        log.info("JSON 저장 완료 ({}건, shard={}, path={})", listings.size, shardLabel(), filePath)
    }

    override fun loadRunProgress(): RunProgress? {
        val runProgressPath = runProgressPath()
        if (!Files.exists(runProgressPath)) return null
        return runCatching { objectMapper.readValue<RunProgress>(runProgressPath.toFile()) }
            .onFailure { log.warn("run-progress 로드 실패: {}", it.message) }
            .getOrNull()
    }

    override fun saveRunProgress(progress: RunProgress) {
        val runProgressPath = runProgressPath()
        if (!Files.exists(runProgressPath.parent)) Files.createDirectories(runProgressPath.parent)
        objectMapper.writerWithDefaultPrettyPrinter().writeValue(runProgressPath.toFile(), progress)
        log.info(
            "run-progress 저장 완료 (nextOffset={}, reason={}, blockedRegion={}, shard={}, path={})",
            progress.nextStartRegionOffset,
            progress.reason,
            progress.blockedRegionName ?: "-",
            shardLabel(),
            runProgressPath
        )
    }
}
