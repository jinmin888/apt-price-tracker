package me.aptprice.web

import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.ActiveProfiles

/** 웹 모드(SQLite + API) 빈 구성이 실제로 뜨는지. 네트워크는 쓰지 않는다. */
@SpringBootTest(properties = ["storage.sqlite.path=build/test-web/aptprice.db", "storage.sqlite.import-json-if-empty=false"])
@ActiveProfiles("web")
class WebProfileContextTest {

    @Autowired
    lateinit var api: ApiController

    @Autowired
    lateinit var catalog: CatalogService

    @Test
    fun `web profile starts with sqlite storage and api`() {
        assertNotNull(api)
        assertNotNull(catalog.regions(null, null))
    }
}
