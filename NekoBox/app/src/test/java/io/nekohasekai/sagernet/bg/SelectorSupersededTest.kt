package io.nekohasekai.sagernet.bg

import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.ProxyGroup
import io.nekohasekai.sagernet.fmt.computeGroupMetaDigest
import io.nekohasekai.sagernet.fmt.socks.SOCKSBean
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class SelectorSupersededTest {
    @Test
    fun outdatedRequestDoesNotChangeCoreBeforeOrAfterReadingTarget() = runTest {
        for (startsCurrent in listOf(false, true)) {
            val group = ProxyGroup(id = 1L, isSelector = true)
            val target = ProxyEntity(id = 2L, groupId = group.id).apply { putBean(SOCKSBean()) }
            var isCurrent = startsCurrent
            var readTargetCount = 0
            val outcome = SelectorSwitchCoordinator().requestUiSwitch(
                targetProfileId = target.id,
                readSnapshot = {
                    SelectorRuntimeSnapshot(
                        isConnectingOrConnected = true,
                        isConnectedAndInitialized = true,
                        activeProfileId = 3L,
                        runningSelectorGroupId = group.id,
                        profileTagMap = mapOf(target.id to "old"),
                        tagToProfileId = mapOf("old" to target.id, "latest" to 3L),
                        profileConfigDigests = mapOf(target.id to "matching"),
                        selectorGroupMetaDigest = computeGroupMetaDigest(group),
                    )
                },
                loadTargetAndGroup = { _, _ ->
                    readTargetCount++
                    isCurrent = false
                    target to group
                },
                loadProfile = { error("stale request must not load another profile") },
                selectCoreOutbound = { error("must not overwrite the newer selection") },
                querySelectedCoreTag = { "latest" },
                generateTitle = { error("stale request must not generate a title") },
                commitSelection = { _, _ -> error("stale request must not commit") },
                computeTargetDigest = { _, _ -> "matching" },
                isLatest = { isCurrent },
            )
            assertEquals(SelectorSwitchOutcome.Superseded, outcome)
            assertEquals(if (startsCurrent) 1 else 0, readTargetCount)
        }
    }
}
