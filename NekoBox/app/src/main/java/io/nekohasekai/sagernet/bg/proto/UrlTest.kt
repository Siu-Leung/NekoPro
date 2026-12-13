package io.nekohasekai.sagernet.bg.proto

import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProxyEntity

// The standard Mieru handshake alone allows ten seconds for a reply.
internal const val MIERU_URL_TEST_MS = 15000

class UrlTest {

    val link = DataStore.connectionTestURL
    // 组内多端点 DNS 需要先做一次解析，留给握手的时间不能太紧。
    private val timeout = 8000

    suspend fun doTest(profile: ProxyEntity): Int {
        val budget = if (profile.type == ProxyEntity.TYPE_MIERU) MIERU_URL_TEST_MS else timeout
        return TestInstance(profile, link, budget).doTest()
    }

}