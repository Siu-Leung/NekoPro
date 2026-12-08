package io.nekohasekai.sagernet.bg.proto

import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.bg.ServiceNotification
import io.nekohasekai.sagernet.database.ProxyEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking


class ProxyInstance(profile: ProxyEntity, var service: BaseService.Interface? = null) :
    BoxInstance(profile) {

    var notTmp = true

    @Volatile
    var activeProfileId: Long = profile.id

    var lastSelectorGroupId = -1L
    var displayProfileName = ServiceNotification.genTitle(profile)

    // for TrafficLooper
    private val looperLock = Any()
    private val looperScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile
    private var closed = false
    var looper: TrafficLooper? = null

    override fun buildConfig() {
        super.buildConfig()
        lastSelectorGroupId = super.config.selectorGroupId
    }

    // only use this in temporary instance
    fun buildConfigTmp() {
        notTmp = false
        buildConfig()
    }

    override suspend fun init() {
        super.init()
    }

    override suspend fun loadConfig() {
        super.loadConfig()
        val statsTags = hashSetOf(
            io.nekohasekai.sagernet.fmt.TAG_PROXY,
            io.nekohasekai.sagernet.fmt.TAG_BYPASS,
            io.nekohasekai.sagernet.fmt.TAG_DIRECT,
        ).apply {
            addAll(config.trafficMap.keys)
        }
        box.setV2rayStats(statsTags.joinToString("\n"))
    }

    override fun launch() {
        box.setAsMain()
        super.launch() // start box
        if (config.selectorGroupId >= 0L) {
            val targetId = activeProfileId
            config.profileTagMap[targetId]?.takeIf { it.isNotBlank() }?.let { selectedTag ->
                if (box.selectOutbound(selectedTag)) {
                    activeProfileId = targetId
                }
            }
        }
        synchronized(looperLock) {
            if (!closed) {
                looper = service?.let { TrafficLooper(it.data, looperScope) }?.also { it.start() }
            }
        }
    }

    fun resetGroupTraffic(groupId: Long) {
        val currentLooper = synchronized(looperLock) { looper }
        if (currentLooper != null) {
            currentLooper.clearGroupTraffic(groupId)
        } else if (::config.isInitialized) {
            config.trafficMap.values.forEach { entities ->
                for (ent in entities) {
                    if (ent.groupId == groupId) {
                        ent.tx = 0L
                        ent.rx = 0L
                    }
                }
            }
        }
    }

    override fun close() {
        val runningLooper = synchronized(looperLock) {
            closed = true
            val current = looper
            looper = null
            current
        }
        runBlocking {
            runningLooper?.stop()
        }
        looperScope.cancel()
        super.close()
    }
}
