package io.nekohasekai.sagernet.ui

import android.content.Intent
import android.os.Bundle
import android.text.format.Formatter
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.widget.PopupMenu
import androidx.appcompat.widget.Toolbar
import androidx.core.view.*
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.nekohasekai.sagernet.GroupType
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.*
import io.nekohasekai.sagernet.databinding.LayoutGroupItemBinding
import io.nekohasekai.sagernet.fmt.toUniversalLink
import io.nekohasekai.sagernet.group.GroupUpdater
import io.nekohasekai.sagernet.ktx.*
import io.nekohasekai.sagernet.widget.ListListener
import io.nekohasekai.sagernet.widget.QRCodeDialog
import io.nekohasekai.sagernet.widget.UndoSnackbarManager
import androidx.lifecycle.lifecycleScope
import io.nekohasekai.sagernet.ipinfo.NodeShareExport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import moe.matsuri.nb4a.proxy.config.ConfigBean
import moe.matsuri.nb4a.proxy.neko.NekoBean
import moe.matsuri.nb4a.utils.Util
import moe.matsuri.nb4a.utils.toBytesString
import java.lang.NumberFormatException
import java.util.*

internal fun isExportableInGroupShare(node: ProxyEntity): Boolean {
    if (!node.haveLink() || node.type == ProxyEntity.TYPE_NEKO) return false
    val bean = runCatching { node.requireBean() }.getOrNull() ?: return false
    if (bean is ConfigBean && bean.type == 0) return false
    if (bean is NekoBean) return false
    return true
}

class GroupFragment : ToolbarFragment(R.layout.layout_group),
    Toolbar.OnMenuItemClickListener {

    lateinit var activity: MainActivity
    lateinit var groupListView: RecyclerView
    lateinit var layoutManager: LinearLayoutManager
    lateinit var groupAdapter: GroupAdapter
    lateinit var undoManager: UndoSnackbarManager<ProxyGroup>
    private val dbWriteMutex = Mutex()

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        activity = requireActivity() as MainActivity

        ViewCompat.setOnApplyWindowInsetsListener(view, ListListener)
        toolbar.setTitle(R.string.menu_group)
        toolbar.inflateMenu(R.menu.add_group_menu)
        toolbar.setOnMenuItemClickListener(this)

        groupListView = view.findViewById(R.id.group_list)
        layoutManager = FixedLinearLayoutManager(groupListView)
        groupListView.layoutManager = layoutManager
        groupAdapter = GroupAdapter()
        GroupManager.addListener(groupAdapter)
        groupListView.adapter = groupAdapter

        undoManager = UndoSnackbarManager(activity, groupAdapter)

        ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN, ItemTouchHelper.START
        ) {
            override fun getSwipeDirs(
                recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder
            ): Int {
                val proxyGroup = (viewHolder as GroupHolder).proxyGroup
                if (proxyGroup.ungrouped || proxyGroup.id in GroupUpdater.updating) {
                    return 0
                }
                return super.getSwipeDirs(recyclerView, viewHolder)
            }

            override fun getDragDirs(
                recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder
            ): Int {
                val proxyGroup = (viewHolder as GroupHolder).proxyGroup
                if (proxyGroup.ungrouped || proxyGroup.id in GroupUpdater.updating) {
                    return 0
                }
                return super.getDragDirs(recyclerView, viewHolder)
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {
                val index = viewHolder.bindingAdapterPosition
                if (index == RecyclerView.NO_POSITION) return
                val targetGroup = (viewHolder as GroupHolder).proxyGroup
                groupAdapter.markPendingUndoDelete(targetGroup.id)
                groupAdapter.remove(index)
                undoManager.remove(index to targetGroup)
            }

            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder,
            ): Boolean {
                val from = viewHolder.bindingAdapterPosition
                val to = target.bindingAdapterPosition
                if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION) return false
                val targetGroup = (target as? GroupHolder)?.proxyGroup ?: return false
                if (targetGroup.ungrouped || targetGroup.id in GroupUpdater.updating) return false
                groupAdapter.move(from, to)
                return true
            }

            override fun clearView(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
            ) {
                super.clearView(recyclerView, viewHolder)
                groupAdapter.commitMove()
            }
        }).attachToRecyclerView(groupListView)

    }

    override fun onMenuItemClick(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.action_new_group -> {
                startActivity(Intent(context, GroupSettingsActivity::class.java))
            }

            R.id.action_update_all -> {
                MaterialAlertDialogBuilder(requireContext()).setTitle(R.string.confirm)
                    .setMessage(R.string.update_all_subscription)
                    .setPositiveButton(R.string.yes) { _, _ ->
                        runOnDefaultDispatcher {
                            SagerDatabase.groupDao.allGroups()
                                .filter { it.type == GroupType.SUBSCRIPTION }
                                .forEach {
                                    GroupUpdater.startUpdate(it, true)
                                }
                        }
                    }
                    .setNegativeButton(R.string.no, null)
                    .show()
            }
        }
        return true
    }

    private var pendingExportGroupId: Long? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingExportGroupId = savedInstanceState?.getLong(EXPORT_GROUP_STATE)?.takeIf { it > 0L }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        pendingExportGroupId?.let { outState.putLong(EXPORT_GROUP_STATE, it) }
    }

    private companion object {
        const val EXPORT_GROUP_STATE = "groupExport.id"
    }

    /** Build a single resolver snapshot for a deliberate group export. */
    private suspend fun groupExport(groupId: Long): Pair<String, Int> =
        withContext(Dispatchers.IO) {
            val group = SagerDatabase.groupDao.getById(groupId)
                ?: error("The selected group no longer exists")
            val snapshot = NodeShareExport(group.effectiveNodeDnsList())
            val links = mutableListOf<String>()
            for (node in SagerDatabase.proxyDao.getByGroup(groupId)) {
                currentCoroutineContext().ensureActive()
                if (!isExportableInGroupShare(node)) continue
                val exported = runCatching { snapshot.link(node) }
                    .onFailure { Logs.w(it) }
                    .getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?: continue
                links += exported
            }
            links.joinToString("\n") to snapshot.unresolvedCount
        }

    private val exportProfiles =
        registerForActivityResult(ActivityResultContracts.CreateDocument()) { data ->
            val groupId = pendingExportGroupId
            pendingExportGroupId = null
            if (data == null || groupId == null) return@registerForActivityResult
            val resolver = requireContext().contentResolver
            viewLifecycleOwner.lifecycleScope.launch {
                try {
                    val (links, unresolved) = groupExport(groupId)
                    withContext(Dispatchers.IO) {
                        checkNotNull(resolver.openOutputStream(data)).bufferedWriter().use { it.write(links) }
                    }
                    if (isAdded) showGroupExportResult(true, unresolved)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    if (isAdded) showGroupExportResult(false, 0)
                }
            }
        }

    /** Report partial export separately from a successful file or clipboard operation. */
    private fun showGroupExportResult(success: Boolean, unresolved: Int) {
        val message = when {
            !success -> R.string.action_export_err
            unresolved > 0 -> R.string.share_entry_ip_unavailable
            else -> R.string.action_export_msg
        }
        snackbar(getString(message)).show()
    }

    inner class GroupAdapter : RecyclerView.Adapter<GroupHolder>(),
        GroupManager.Listener,
        UndoSnackbarManager.Interface<ProxyGroup> {

        val groupList = ArrayList<ProxyGroup>()
        private val pendingUndoDeleteIds = java.util.Collections.synchronizedSet(HashSet<Long>())

        fun markPendingUndoDelete(groupId: Long) {
            pendingUndoDeleteIds.add(groupId)
        }

        suspend fun reload() {
            val pendingDeletes = synchronized(pendingUndoDeleteIds) { HashSet(pendingUndoDeleteIds) }
            val groups = withContext(Dispatchers.IO) {
                val all = SagerDatabase.groupDao.allGroups()
                    .filterNot { it.id in pendingDeletes }
                    .toMutableList()
                val ungrouped = all.find { it.ungrouped }
                if (all.size > 1 && ungrouped != null && SagerDatabase.proxyDao.countByGroup(ungrouped.id) == 0L) {
                    all.removeAll { it.ungrouped }
                }
                all
            }
            onMainDispatcher {
                groupList.clear()
                groupList.addAll(groups)
                notifyDataSetChanged()
            }
        }

        init {
            setHasStableIds(true)

            runOnDefaultDispatcher {
                reload()
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): GroupHolder {
            return GroupHolder(LayoutGroupItemBinding.inflate(layoutInflater, parent, false))
        }

        override fun onBindViewHolder(holder: GroupHolder, position: Int) {
            holder.bind(groupList[position])
        }

        override fun getItemCount(): Int {
            return groupList.size
        }

        override fun getItemId(position: Int): Long {
            return groupList[position].id
        }

        private val updatedOrders = LinkedHashMap<Long, Long>()

        fun move(from: Int, to: Int) {
            val moved = synchronized(updatedOrders) {
                reorderWithUserOrderById(
                    items = groupList,
                    fromIndex = from,
                    toIndex = to,
                    resolveEntity = { it },
                    getId = { it.id },
                    getOrder = { it.userOrder },
                    setOrder = { entity, order -> entity.userOrder = order },
                    updatedOrders = updatedOrders,
                )
            }
            if (moved) {
                notifyItemMoved(from, to)
            }
        }

        fun commitMove() = runOnDefaultDispatcher {
            dbWriteMutex.withLock {
                val toSave = synchronized(updatedOrders) {
                    if (updatedOrders.isEmpty()) return@withLock
                    LinkedHashMap(updatedOrders).also { updatedOrders.clear() }
                }
                SagerDatabase.instance.runInTransaction {
                    toSave.forEach { (groupId, order) ->
                        SagerDatabase.groupDao.updateUserOrder(groupId, order)
                    }
                }
            }
        }

        fun remove(index: Int) {
            if (index !in groupList.indices) return
            groupList.removeAt(index)
            notifyItemRemoved(index)
        }

        override fun undo(actions: List<Pair<Int, ProxyGroup>>) {
            pendingUndoDeleteIds.removeAll(actions.map { it.second.id })
            for ((index, item) in actions) {
                if (groupList.any { it.id == item.id }) continue
                val insertIndex = index.coerceIn(0, groupList.size)
                groupList.add(insertIndex, item)
                notifyItemInserted(insertIndex)
            }
        }

        override fun commit(actions: List<Pair<Int, ProxyGroup>>) {
            val groups = actions.map { it.second }
            val groupIds = groups.map { it.id }
            runOnDefaultDispatcher {
                try {
                    GroupManager.deleteGroup(groups)
                } finally {
                    pendingUndoDeleteIds.removeAll(groupIds)
                }
                reload()
            }
        }

        override suspend fun groupAdd(group: ProxyGroup) {
            delay(300L)

            onMainDispatcher {
                if (!isAdded) return@onMainDispatcher
                undoManager.flush()
                groupList.add(group)
                notifyItemInserted(groupList.size - 1)

                if (group.type == GroupType.SUBSCRIPTION) {
                    GroupUpdater.startUpdate(group, true)
                }
            }
        }

        override suspend fun groupRemoved(groupId: Long) {
            val totalGroups = withContext(Dispatchers.IO) { SagerDatabase.groupDao.allGroups().size }
            onMainDispatcher {
                if (!isAdded) return@onMainDispatcher
                val latestIdx = groupList.indexOfFirst { it.id == groupId }
                if (latestIdx == -1) return@onMainDispatcher
                undoManager.flush()
                if (totalGroups <= 2) {
                    runOnDefaultDispatcher {
                        reload()
                    }
                } else {
                    groupList.removeAt(latestIdx)
                    notifyItemRemoved(latestIdx)
                }
            }
        }

        override suspend fun groupUpdated(group: ProxyGroup) {
            if (group.id in pendingUndoDeleteIds) return
            var missing = false
            onMainDispatcher {
                if (!isAdded) return@onMainDispatcher
                val index = groupList.indexOfFirst { it.id == group.id }
                if (index == -1) {
                    missing = true
                } else {
                    groupList[index] = group
                    notifyItemChanged(index)
                }
            }
            if (missing) {
                reload()
            }
        }

        override suspend fun groupUpdated(groupId: Long) {
            if (groupId in pendingUndoDeleteIds) return
            var missing = false
            onMainDispatcher {
                if (!isAdded) return@onMainDispatcher
                val index = groupList.indexOfFirst { it.id == groupId }
                if (index == -1) {
                    missing = true
                } else {
                    notifyItemChanged(index)
                }
            }
            if (missing) {
                reload()
            }
        }

    }

    override fun onDestroyView() {
        if (::groupAdapter.isInitialized) {
            GroupManager.removeListener(groupAdapter)
        }
        if (::undoManager.isInitialized) {
            undoManager.flush()
        }
        super.onDestroyView()
    }

    override fun onDestroy() {
        if (::groupAdapter.isInitialized) {
            GroupManager.removeListener(groupAdapter)
        }

        super.onDestroy()

        if (!::undoManager.isInitialized) return
        undoManager.flush()
    }

    inner class GroupHolder(binding: LayoutGroupItemBinding) :
        RecyclerView.ViewHolder(binding.root),
        PopupMenu.OnMenuItemClickListener {

        lateinit var proxyGroup: ProxyGroup
        val groupName = binding.groupName
        val groupStatus = binding.groupStatus
        val groupTraffic = binding.groupTraffic
        val groupUser = binding.groupUser
        val editButton = binding.edit
        val optionsButton = binding.options
        val configButton = binding.groupConfig
        val updateButton = binding.groupUpdate
        val subscriptionUpdateProgress = binding.subscriptionUpdateProgress

        override fun onMenuItemClick(item: MenuItem): Boolean {
            return handleGroupMenuItemClick(item, proxyGroup)
        }

        private fun handleGroupMenuItemClick(item: MenuItem, targetGroup: ProxyGroup): Boolean {
            val targetGroupId = targetGroup.id
            val targetGroupName = targetGroup.displayName()

            fun export(link: String) {
                val success = SagerNet.trySetPrimaryClip(link, sensitive = true)
                activity.snackbar(if (success) R.string.action_export_msg else R.string.action_export_err)
                    .show()
            }

            when (item.itemId) {
                R.id.action_edit_subscription_config -> {
                    startActivity(
                        Intent(requireContext(), SubscriptionConfigActivity::class.java).apply {
                            putExtra(SubscriptionConfigActivity.EXTRA_GROUP_ID, targetGroupId)
                        }
                    )
                }

                R.id.action_group_private_dns -> {
                    PrivateDnsDialogHelper.showManagerForGroup(activity, targetGroupId)
                }

                R.id.action_universal_qr -> {
                    QRCodeDialog(
                        targetGroup.toUniversalLink(), targetGroupName
                    ).showAllowingStateLoss(parentFragmentManager)
                }

                R.id.action_universal_clipboard -> {
                    export(targetGroup.toUniversalLink())
                }

                R.id.action_export_clipboard -> {
                    viewLifecycleOwner.lifecycleScope.launch {
                        try {
                            val (links, unresolved) = groupExport(targetGroupId)
                            if (isAdded) showGroupExportResult(
                                SagerNet.trySetPrimaryClip(links, sensitive = true),
                                unresolved,
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            if (isAdded) showGroupExportResult(false, 0)
                        }
                    }
                }

                R.id.action_export_file -> {
                    pendingExportGroupId = targetGroupId
                    startFilesForResult(exportProfiles, "profiles_${targetGroupName}.txt")
                }

                R.id.action_clear -> {
                    MaterialAlertDialogBuilder(requireContext()).setTitle(R.string.confirm)
                        .setMessage(R.string.clear_profiles_message)
                        .setPositiveButton(R.string.yes) { _, _ ->
                            runOnDefaultDispatcher {
                                GroupManager.clearGroup(targetGroupId)
                            }
                        }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                }
            }

            return true
        }


        fun bind(group: ProxyGroup) {
            proxyGroup = group

            itemView.setOnClickListener { }

            val isSubscription = proxyGroup.type == GroupType.SUBSCRIPTION
            editButton.isGone = proxyGroup.ungrouped
            configButton.isVisible = isSubscription
            updateButton.isInvisible = !isSubscription
            groupName.text = proxyGroup.displayName()

            editButton.setOnClickListener {
                startActivity(Intent(it.context, GroupSettingsActivity::class.java).apply {
                    putExtra(GroupSettingsActivity.EXTRA_GROUP_ID, group.id)
                })
            }

            configButton.setOnClickListener {
                startActivity(Intent(it.context, SubscriptionConfigActivity::class.java).apply {
                    putExtra(SubscriptionConfigActivity.EXTRA_GROUP_ID, group.id)
                })
            }

            updateButton.setOnClickListener {
                GroupUpdater.startUpdate(group, true)
            }

            optionsButton.setOnClickListener {
                val snapshotGroup = group
                val popup = PopupMenu(requireContext(), it)
                popup.menuInflater.inflate(R.menu.group_action_menu, popup.menu)

                if (snapshotGroup.type != GroupType.SUBSCRIPTION) {
                    popup.menu.removeItem(R.id.action_share_subscription)
                    popup.menu.removeItem(R.id.action_edit_subscription_config)
                }
                popup.setOnMenuItemClickListener { menuItem ->
                    handleGroupMenuItemClick(menuItem, snapshotGroup)
                }
                popup.show()
            }

            if (proxyGroup.id in GroupUpdater.updating) {
                (groupName.parent as LinearLayout).apply {
                    setPadding(paddingLeft, dp2px(11), paddingRight, paddingBottom)
                }

                subscriptionUpdateProgress.isVisible = true

                if (!GroupUpdater.progress.containsKey(proxyGroup.id)) {
                    subscriptionUpdateProgress.isIndeterminate = true
                } else {
                    subscriptionUpdateProgress.isIndeterminate = false
                    GroupUpdater.progress[proxyGroup.id]?.let {
                        subscriptionUpdateProgress.max = it.max
                        subscriptionUpdateProgress.progress = it.progress
                    }
                }

                configButton.isVisible = false
                updateButton.isInvisible = true
                editButton.isGone = true
            } else {
                (groupName.parent as LinearLayout).apply {
                    setPadding(paddingLeft, dp2px(15), paddingRight, paddingBottom)
                }

                subscriptionUpdateProgress.isVisible = false
                configButton.isVisible = isSubscription
                updateButton.isInvisible = !isSubscription
                editButton.isGone = proxyGroup.ungrouped
            }

            val subscription = proxyGroup.subscription
            val bytesUsed = subscription?.bytesUsed ?: 0L
            val bytesRemaining = subscription?.bytesRemaining ?: 0L
            if (subscription != null && bytesUsed > 0L) { // SIP008 & Open Online Config
                groupTraffic.isVisible = true
                groupTraffic.text = if (bytesRemaining > 0L) {
                    app.getString(
                        R.string.subscription_traffic, Formatter.formatFileSize(
                            app, bytesUsed
                        ), Formatter.formatFileSize(
                            app, bytesRemaining
                        )
                    )
                } else {
                    app.getString(
                        R.string.subscription_used, Formatter.formatFileSize(
                            app, bytesUsed
                        )
                    )
                }
                groupStatus.setPadding(0)
            } else if (subscription != null && !subscription.subscriptionUserinfo.isNullOrBlank()) { // Raw
                var text = ""
                val userInfo = subscription.subscriptionUserinfo.orEmpty()

                fun get(regex: String): String? {
                    return regex.toRegex().findAll(userInfo).mapNotNull {
                        if (it.groupValues.size > 1) it.groupValues[1] else null
                    }.firstOrNull()
                }

                try {
                    var used: Long = 0
                    get("upload=([0-9]+)")?.apply {
                        used += toLong()
                    }
                    get("download=([0-9]+)")?.apply {
                        used += toLong()
                    }
                    val total = get("total=([0-9]+)")?.toLong() ?: 0
                    val remain = total - used
                    if (used > 0 || total > 0) {
                        text += if (remain > 0) {
                            app.getString(
                                R.string.subscription_traffic,
                                used.toBytesString(),
                                remain.toBytesString()
                            )
                        } else {
                            app.getString(R.string.subscription_used, used.toBytesString())
                        }
                    }
                    get("expire=([0-9]+)")?.apply {
                        text += "\n"
                        text += app.getString(
                            R.string.subscription_expire,
                            Util.timeStamp2Text(this.toLong() * 1000)
                        )
                    }
                } catch (_: NumberFormatException) {
                    // ignore
                }

                if (text.isNotEmpty()) {
                    groupTraffic.isVisible = true
                    groupTraffic.text = text
                    groupStatus.setPadding(0)
                } else {
                    groupTraffic.isVisible = false
                    groupTraffic.text = ""
                    groupStatus.setPadding(0, 0, 0, dp2px(4))
                }
            } else {
                groupTraffic.isVisible = false
                groupTraffic.text = ""
                groupStatus.setPadding(0, 0, 0, dp2px(4))
            }

            groupUser.text = subscription?.username ?: ""
            groupStatus.text = ""

            val boundGroupId = group.id
            runOnDefaultDispatcher {
                val size = SagerDatabase.proxyDao.countByGroup(boundGroupId)
                val hasMissingChainProxy =
                    (group.frontProxy > 0L && SagerDatabase.proxyDao.getById(group.frontProxy) == null) ||
                        (group.landingProxy > 0L && SagerDatabase.proxyDao.getById(group.landingProxy) == null)
                onMainDispatcher {
                    if (!isAdded || proxyGroup.id != boundGroupId) return@onMainDispatcher
                    @Suppress("DEPRECATION") val baseStatus = when (group.type) {
                        GroupType.BASIC -> {
                            if (size == 0L) {
                                app.getString(R.string.group_status_empty)
                            } else {
                                app.getString(R.string.group_status_proxies, size)
                            }
                        }

                        GroupType.SUBSCRIPTION -> {
                            val lastUpdatedSec = group.subscription?.lastUpdated ?: 0
                            if (size == 0L) {
                                app.getString(R.string.group_status_empty_subscription)
                            } else if (lastUpdatedSec > 0) {
                                val date = Date(lastUpdatedSec * 1000L)
                                app.getString(
                                    R.string.group_status_proxies_subscription,
                                    size,
                                    "${date.month + 1} - ${date.date}"
                                )
                            } else {
                                app.getString(R.string.group_status_proxies, size)
                            }
                        }
                        else -> ""
                    }
                    groupStatus.text = if (hasMissingChainProxy) {
                        val warn = app.getString(R.string.group_missing_chain_proxy)
                        if (baseStatus.isNotEmpty()) "$baseStatus\n$warn" else warn
                    } else {
                        baseStatus
                    }
                }

            }

        }
    }

}