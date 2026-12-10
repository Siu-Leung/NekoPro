package io.nekohasekai.sagernet.ui.profile

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.text.format.Formatter
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.component1
import androidx.activity.result.component2
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.isVisible
import androidx.preference.PreferenceFragmentCompat
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.databinding.LayoutAddEntityBinding
import io.nekohasekai.sagernet.databinding.LayoutProfileBinding
import io.nekohasekai.sagernet.fmt.internal.ChainBean
import io.nekohasekai.sagernet.ktx.*
import io.nekohasekai.sagernet.ui.ProfileSelectActivity
import io.nekohasekai.sagernet.ui.reorderRemoveInsert
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.matsuri.nb4a.Protocols.getProtocolColor

internal fun chainTransitivelyReaches(
    startChainId: Long,
    targetProfileId: Long,
    lookupChainHops: (Long) -> List<Long>?,
    visited: MutableSet<Long> = HashSet(),
): Boolean {
    if (startChainId <= 0L || targetProfileId <= 0L) return false
    if (startChainId == targetProfileId) return true
    if (!visited.add(startChainId)) return false
    val hops = lookupChainHops(startChainId) ?: return false
    if (targetProfileId in hops) return true
    for (hopId in hops) {
        if (chainTransitivelyReaches(hopId, targetProfileId, lookupChainHops, visited)) {
            return true
        }
    }
    return false
}

internal fun isChainHopCandidateAllowed(
    editingChainId: Long,
    currentHops: List<Pair<Long, Int>>,
    replacingSlotIndex: Int,
    candidateId: Long,
    candidateType: Int,
    lookupChainHops: (Long) -> List<Long>?,
): Boolean {
    if (editingChainId > 0L && candidateId == editingChainId) return false
    if (candidateType == ProxyEntity.TYPE_CHAIN && editingChainId > 0L) {
        if (chainTransitivelyReaches(candidateId, editingChainId, lookupChainHops)) {
            return false
        }
    }
    for ((index, existing) in currentHops.withIndex()) {
        if (replacingSlotIndex >= 0 && index == replacingSlotIndex) continue
        val (existingId, existingType) = existing
        if (existingType == ProxyEntity.TYPE_CHAIN && candidateType == ProxyEntity.TYPE_CHAIN) {
            if (existingId == candidateId) return false
            if (chainTransitivelyReaches(existingId, candidateId, lookupChainHops)) return false
            if (chainTransitivelyReaches(candidateId, existingId, lookupChainHops)) return false
        }
    }
    return true
}

internal data class ChainHopItem(
    val profileId: Long,
    val entity: ProxyEntity?,
) {
    val isMissing: Boolean get() = entity == null
}

internal fun resolveChainHopItems(
    hopIds: List<Long>,
    resolvedById: Map<Long, ProxyEntity>,
): List<ChainHopItem> = hopIds.map { id ->
    ChainHopItem(profileId = id, entity = resolvedById[id])
}

class ChainSettingsActivity : ProfileSettingsActivity<ChainBean>(R.layout.layout_chain_settings) {

    companion object {
        private const val STATE_CHAIN_PROXY_IDS = "state_chain_proxy_ids"
        private const val STATE_REPLACING = "state_chain_replacing"
    }

    override fun createEntity() = ChainBean()

    internal val proxyList = ArrayList<ChainHopItem>()
    @Volatile
    private var initialLoadCompleted = false
    private val initialLoadDone = CompletableDeferred<Unit>()
    @Volatile
    private var pendingRestoredIds: LongArray? = null

    private fun syncProxyIdsToCache() {
        DataStore.serverProtocol = proxyList.joinToString(",") { it.profileId.toString() }
    }

    override fun ChainBean.init() {
        DataStore.profileName = name!!
        val idsToLoad = pendingRestoredIds?.toList() ?: proxies.orEmpty()
        DataStore.serverProtocol = idsToLoad.joinToString(",")
    }

    override fun ChainBean.serialize() {
        name = DataStore.profileName
        proxies = proxyList.map { it.profileId }.toMutableList()
        initializeDefaultValues()
    }

    override suspend fun saveAndExit() {
        initialLoadDone.await()
        super.saveAndExit()
    }

    override fun PreferenceFragmentCompat.createPreferences(
        savedInstanceState: Bundle?,
        rootKey: String?,
    ) {
        addPreferencesFromResource(R.xml.name_preferences)
    }

    lateinit var configurationList: RecyclerView
    lateinit var configurationAdapter: ProxiesAdapter
    lateinit var layoutManager: LinearLayoutManager

    override fun onSaveInstanceState(outState: Bundle) {
        val snapshotIds = if (initialLoadCompleted) {
            proxyList.map { it.profileId }.toLongArray()
        } else {
            pendingRestoredIds ?: DataStore.serverProtocol.split(",")
                .mapNotNull { it.trim().takeIf(String::isNotEmpty)?.toLongOrNull() }
                .toLongArray()
        }
        outState.putLongArray(STATE_CHAIN_PROXY_IDS, snapshotIds)
        outState.putInt(STATE_REPLACING, replacing)
        super.onSaveInstanceState(outState)
    }

    @SuppressLint("InlinedApi")
    override fun onCreate(savedInstanceState: Bundle?) {
        if (savedInstanceState != null) {
            replacing = savedInstanceState.getInt(STATE_REPLACING, 0)
            pendingRestoredIds = savedInstanceState.getLongArray(STATE_CHAIN_PROXY_IDS)
        }
        super.onCreate(savedInstanceState)

        supportActionBar!!.setTitle(R.string.chain_settings)
        configurationList = findViewById(R.id.configuration_list)
        layoutManager = FixedLinearLayoutManager(configurationList)
        configurationList.layoutManager = layoutManager
        configurationAdapter = ProxiesAdapter()
        configurationList.adapter = configurationAdapter

        ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN, ItemTouchHelper.START
        ) {
            override fun getSwipeDirs(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
            ) = if (viewHolder is ProfileHolder) {
                super.getSwipeDirs(recyclerView, viewHolder)
            } else 0

            override fun getDragDirs(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
            ) = if (viewHolder is ProfileHolder) {
                super.getDragDirs(recyclerView, viewHolder)
            } else 0

            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder,
            ): Boolean {
                val from = viewHolder.bindingAdapterPosition
                val to = target.bindingAdapterPosition
                if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION) return false
                return if (target !is ProfileHolder) false else {
                    configurationAdapter.move(from, to)
                    true
                }
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {
                val pos = viewHolder.bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION) return
                configurationAdapter.remove(pos)
            }

        }).attachToRecyclerView(configurationList)
    }

    override fun PreferenceFragmentCompat.viewCreated(view: View, savedInstanceState: Bundle?) {
        view.rootView.findViewById<RecyclerView>(R.id.recycler_view).apply {
            (layoutParams ?: LinearLayout.LayoutParams(-1, -2)).apply {
                height = -2
                layoutParams = this
            }
        }

        runOnDefaultDispatcher {
            configurationAdapter.reload()
        }
    }

    inner class ProxiesAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        suspend fun reload() {
            initDone.await()
            try {
                val restoredSnapshot = pendingRestoredIds?.toList()
                val idList = restoredSnapshot
                    ?: DataStore.serverProtocol.split(",")
                        .mapNotNull { it.trim().takeIf(String::isNotEmpty)?.toLongOrNull() }
                if (restoredSnapshot != null) {
                    DataStore.serverProtocol = restoredSnapshot.joinToString(",")
                }
                val loaded = withContext(Dispatchers.IO) {
                    if (idList.isEmpty()) {
                        emptyList()
                    } else {
                        val profiles = ProfileManager.getProfiles(idList).associateBy { it.id }
                        resolveChainHopItems(idList, profiles)
                    }
                }
                onMainDispatcher {
                    proxyList.clear()
                    proxyList.addAll(loaded)
                    pendingRestoredIds = null
                    initialLoadCompleted = true
                    notifyDataSetChanged()
                }
            } finally {
                initialLoadDone.complete(Unit)
            }
        }

        fun move(from: Int, to: Int) {
            if (from <= 0 || to <= 0) return
            if (proxyList.reorderRemoveInsert(from - 1, to - 1)) {
                syncProxyIdsToCache()
                notifyItemMoved(from, to)
                DataStore.dirty = true
            }
        }

        fun remove(index: Int) {
            val listIndex = index - 1
            if (listIndex !in proxyList.indices) return
            proxyList.removeAt(listIndex)
            syncProxyIdsToCache()
            notifyItemRemoved(index)
            DataStore.dirty = true
        }

        override fun getItemId(position: Int): Long {
            return if (position == 0) 0 else proxyList[position - 1].profileId
        }

        override fun getItemViewType(position: Int): Int {
            return if (position == 0) 0 else 1
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            return if (viewType == 0) {
                AddHolder(LayoutAddEntityBinding.inflate(layoutInflater, parent, false))
            } else {
                ProfileHolder(LayoutProfileBinding.inflate(layoutInflater, parent, false))
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            if (holder is AddHolder) {
                holder.bind()
            } else if (holder is ProfileHolder) {
                holder.bind(proxyList[position - 1])
            }
        }

        override fun getItemCount(): Int {
            return proxyList.size + 1
        }

    }

    fun testProfileAllowed(profile: ProxyEntity, currentHopsSnapshot: List<Pair<Long, Int>>): Boolean {
        return isChainHopCandidateAllowed(
            editingChainId = DataStore.editingId,
            currentHops = currentHopsSnapshot,
            replacingSlotIndex = replacing - 1,
            candidateId = profile.id,
            candidateType = profile.type,
            lookupChainHops = { chainId ->
                val ent = ProfileManager.getProfile(chainId)
                if (ent?.type == ProxyEntity.TYPE_CHAIN) ent.chainBean?.proxies else null
            },
        )
    }

    var replacing = 0

    val selectProfileForAdd =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { (resultCode, data) ->
            if (resultCode == Activity.RESULT_OK) runOnDefaultDispatcher {
                initialLoadDone.await()
                val currentSnapshot = onMainDispatcher {
                    proxyList.map { it.profileId to (it.entity?.type ?: -1) }
                }
                val selectedId = data?.getLongExtra(ProfileSelectActivity.EXTRA_PROFILE_ID, 0L) ?: 0L
                val profile = ProfileManager.getProfile(selectedId) ?: return@runOnDefaultDispatcher

                if (!testProfileAllowed(profile, currentSnapshot)) {
                    onMainDispatcher {
                        if (isFinishing || isDestroyed) return@onMainDispatcher
                        MaterialAlertDialogBuilder(this@ChainSettingsActivity).setTitle(R.string.circular_reference)
                            .setMessage(R.string.circular_reference_sum)
                            .setPositiveButton(android.R.string.ok, null).show()
                    }
                } else {
                    onMainDispatcher {
                        if (isFinishing || isDestroyed) return@onMainDispatcher
                        val hopItem = ChainHopItem(profile.id, profile)
                        DataStore.dirty = true
                        if (replacing > 0 && replacing - 1 in proxyList.indices) {
                            proxyList[replacing - 1] = hopItem
                            syncProxyIdsToCache()
                            configurationAdapter.notifyItemChanged(replacing)
                        } else {
                            proxyList.add(hopItem)
                            syncProxyIdsToCache()
                            configurationAdapter.notifyItemInserted(proxyList.size)
                        }
                        replacing = 0
                    }
                }
            }
        }

    inner class AddHolder(val binding: LayoutAddEntityBinding) :
        RecyclerView.ViewHolder(binding.root) {
        fun bind() {
            binding.root.setOnClickListener {
                replacing = 0
                selectProfileForAdd.launch(
                    Intent(
                        this@ChainSettingsActivity, ProfileSelectActivity::class.java
                    )
                )
            }
        }
    }

    inner class ProfileHolder(binding: LayoutProfileBinding) :
        RecyclerView.ViewHolder(binding.root) {

        val profileName = binding.profileName
        val profileType = binding.profileType
        val trafficText: TextView = binding.trafficText
        val editButton = binding.edit
        val shareLayout = binding.share

        internal fun bind(item: ChainHopItem) {
            val proxyEntity = item.entity
            if (proxyEntity != null) {
                profileName.text = proxyEntity.displayName()
                profileType.text = proxyEntity.displayType()
                profileType.setTextColor(getProtocolColor(proxyEntity.type))

                val rx = proxyEntity.rx
                val tx = proxyEntity.tx

                val showTraffic = rx + tx != 0L
                trafficText.isVisible = showTraffic
                if (showTraffic) {
                    trafficText.text = itemView.context.getString(
                        R.string.traffic,
                        Formatter.formatFileSize(itemView.context, tx),
                        Formatter.formatFileSize(itemView.context, rx)
                    )
                }
            } else {
                profileName.text = "${itemView.context.getString(R.string.error_title)} (#${item.profileId})"
                profileType.text = itemView.context.getString(R.string.error_title)
                profileType.setTextColor(itemView.context.getColour(R.color.surge_red))
                trafficText.isVisible = false
            }

            editButton.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION || pos <= 0) return@setOnClickListener
                replacing = pos
                selectProfileForAdd.launch(Intent(
                    this@ChainSettingsActivity, ProfileSelectActivity::class.java
                ).apply {
                    if (proxyEntity != null) {
                        putExtra(ProfileSelectActivity.EXTRA_SELECTED, proxyEntity)
                    }
                })
            }

            shareLayout.isVisible = false
        }

    }

}