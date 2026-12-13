package io.nekohasekai.sagernet.ui

import android.content.Intent
import android.os.Bundle
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.widget.Toolbar
import androidx.core.view.ViewCompat
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.database.RuleEntity
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.databinding.LayoutEmptyRouteBinding
import io.nekohasekai.sagernet.databinding.LayoutRouteItemBinding
import io.nekohasekai.sagernet.ktx.*
import io.nekohasekai.sagernet.widget.ListListener
import io.nekohasekai.sagernet.widget.UndoSnackbarManager
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class RouteFragment : ToolbarFragment(R.layout.layout_route), Toolbar.OnMenuItemClickListener {

    lateinit var activity: MainActivity
    lateinit var ruleListView: RecyclerView
    lateinit var ruleAdapter: RuleAdapter
    lateinit var undoManager: UndoSnackbarManager<RuleEntity>
    private val dbWriteMutex = Mutex()
    private val toggleQueue = SerializedRuleToggleQueue(dbWriteMutex)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        activity = requireActivity() as MainActivity

        ViewCompat.setOnApplyWindowInsetsListener(view, ListListener)
        toolbar.setTitle(R.string.menu_route)
        toolbar.inflateMenu(R.menu.add_route_menu)
        toolbar.setOnMenuItemClickListener(this)

        ruleListView = view.findViewById(R.id.route_list)
        ruleListView.layoutManager = FixedLinearLayoutManager(ruleListView)
        ruleAdapter = RuleAdapter()
        ProfileManager.addListener(ruleAdapter)
        ruleListView.adapter = ruleAdapter
        undoManager = UndoSnackbarManager(activity, ruleAdapter)

        ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(ItemTouchHelper.UP or ItemTouchHelper.DOWN, ItemTouchHelper.START) {

            override fun getSwipeDirs(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
            ) = if (viewHolder is RuleAdapter.DocumentHolder) {
                0
            } else {
                super.getSwipeDirs(recyclerView, viewHolder)
            }

            override fun getDragDirs(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
            ) = if (viewHolder is RuleAdapter.DocumentHolder) {
                0
            } else {
                super.getDragDirs(recyclerView, viewHolder)
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {
                val index = viewHolder.bindingAdapterPosition
                if (index == RecyclerView.NO_POSITION || index <= 0) return
                ruleAdapter.remove(index)
                undoManager.remove(index to (viewHolder as RuleAdapter.RuleHolder).rule)
            }

            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder,
            ): Boolean {
                val from = viewHolder.bindingAdapterPosition
                val to = target.bindingAdapterPosition
                if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION) return false
                return if (target is RuleAdapter.DocumentHolder) {
                    false
                } else {
                    ruleAdapter.move(from, to)
                    true
                }
            }

            override fun clearView(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
            ) {
                super.clearView(recyclerView, viewHolder)
                ruleAdapter.commitMove()
            }
        }).attachToRecyclerView(ruleListView)
    }

    override fun onDestroyView() {
        if (::ruleAdapter.isInitialized) {
            ProfileManager.removeListener(ruleAdapter)
        }
        if (::undoManager.isInitialized) {
            undoManager.flush()
        }
        super.onDestroyView()
    }

    override fun onDestroy() {
        if (::ruleAdapter.isInitialized) {
            ProfileManager.removeListener(ruleAdapter)
        }
        if (::undoManager.isInitialized) {
            undoManager.flush()
        }
        super.onDestroy()
    }

    override fun onMenuItemClick(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.action_new_route -> {
                startActivity(Intent(context, RouteSettingsActivity::class.java))
            }
            R.id.action_reset_route -> {
                MaterialAlertDialogBuilder(activity).setTitle(R.string.confirm)
                    .setMessage(R.string.reset_routes_message)
                    .setPositiveButton(R.string.yes) { _, _ ->
                        if (::undoManager.isInitialized) {
                            undoManager.flush()
                        }
                        runOnDefaultDispatcher {
                            dbWriteMutex.withLock {
                                SagerDatabase.rulesDao.reset()
                                DataStore.rulesFirstCreate = false
                            }
                            ruleAdapter.reload()
                            onMainDispatcher { if (isAdded) needReload() }
                        }
                    }
                    .setNegativeButton(R.string.no, null)
                    .show()
            }
            R.id.action_manage_assets -> {
                startActivity(Intent(requireContext(), AssetsActivity::class.java))
            }
        }
        return true
    }

    inner class RuleAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>(), ProfileManager.RuleListener, UndoSnackbarManager.Interface<RuleEntity> {

        val ruleList = ArrayList<RuleEntity>()
        private val pendingUndoDeleteIds = HashSet<Long>()
        suspend fun reload() {
            val rules = ProfileManager.getRules()
            ruleListView.post {
                if (!isAdded) return@post
                ruleList.clear()
                ruleList.addAll(rules.filterNot { it.id in pendingUndoDeleteIds })
                ruleAdapter.notifyDataSetChanged()
            }
        }

        init {
            runOnDefaultDispatcher {
                reload()
            }
        }

        override fun onCreateViewHolder(
            parent: ViewGroup,
            viewType: Int,
        ): RecyclerView.ViewHolder {
            return if (viewType == 0) {
                DocumentHolder(LayoutEmptyRouteBinding.inflate(layoutInflater, parent, false))
            } else {
                RuleHolder(LayoutRouteItemBinding.inflate(layoutInflater, parent, false))
            }
        }

        override fun getItemViewType(position: Int): Int {
            if (position == 0) return 0
            return 1
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            if (holder is DocumentHolder) {
                holder.bind()
            } else if (holder is RuleHolder) {
                holder.bind(ruleList[position - 1])
            }
        }

        override fun getItemCount(): Int {
            return ruleList.size + 1
        }

        override fun getItemId(position: Int): Long {
            if (position == 0) return 0L
            return ruleList[position - 1].id
        }

        private val updatedOrders = LinkedHashMap<Long, Long>()
        fun move(from: Int, to: Int) {
            val moved = synchronized(updatedOrders) {
                reorderWithUserOrderById(
                    items = ruleList,
                    fromIndex = from - 1,
                    toIndex = to - 1,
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
            var committed = false
            dbWriteMutex.withLock {
                val toSave = synchronized(updatedOrders) {
                    if (updatedOrders.isEmpty()) return@withLock
                    LinkedHashMap(updatedOrders).also { updatedOrders.clear() }
                }
                SagerDatabase.instance.runInTransaction {
                    toSave.forEach { (ruleId, order) ->
                        SagerDatabase.rulesDao.updateUserOrder(ruleId, order)
                    }
                }
                committed = true
            }
            if (committed) {
                onMainDispatcher {
                    if (isAdded) needReload()
                }
            }
        }

        fun remove(index: Int) {
            val listIndex = index - 1
            if (listIndex !in ruleList.indices) return
            val removed = ruleList.removeAt(listIndex)
            pendingUndoDeleteIds.add(removed.id)
            notifyItemRemoved(index)
        }

        override fun undo(actions: List<Pair<Int, RuleEntity>>) {
            for ((index, item) in actions) {
                pendingUndoDeleteIds.remove(item.id)
                if (ruleList.any { it.id == item.id }) continue
                val listIndex = (index - 1).coerceIn(0, ruleList.size)
                ruleList.add(listIndex, item)
                notifyItemInserted(listIndex + 1)
            }
        }

        override fun commit(actions: List<Pair<Int, RuleEntity>>) {
            val rules = actions.map { it.second }
            val committedIds = rules.mapTo(HashSet(rules.size)) { it.id }
            runOnDefaultDispatcher {
                try {
                    ProfileManager.deleteRules(rules)
                } finally {
                    onMainDispatcher {
                        pendingUndoDeleteIds.removeAll(committedIds)
                    }
                }
            }
        }

        override suspend fun onAdd(rule: RuleEntity) {
            ruleListView.post {
                if (!isAdded) return@post
                ruleList.add(rule)
                ruleAdapter.notifyItemInserted(ruleList.size)
                needReload()
            }
        }

        override suspend fun onUpdated(rule: RuleEntity) {
            ruleListView.post {
                if (!isAdded) return@post
                val index = ruleList.indexOfFirst { it.id == rule.id }
                if (index !in ruleList.indices) return@post
                ruleList[index] = rule
                ruleAdapter.notifyItemChanged(index + 1)
                needReload()
            }
        }

        override suspend fun onRemoved(ruleId: Long) {
            ruleListView.post {
                if (!isAdded) return@post
                val index = ruleList.indexOfFirst { it.id == ruleId }
                if (index in ruleList.indices) {
                    ruleList.removeAt(index)
                    ruleAdapter.notifyItemRemoved(index + 1)
                }
                needReload()
            }
        }

        override suspend fun onCleared() {
            ruleListView.post {
                if (!isAdded) return@post
                ruleList.clear()
                ruleAdapter.notifyDataSetChanged()
                needReload()
            }
        }

        inner class DocumentHolder(binding: LayoutEmptyRouteBinding) : RecyclerView.ViewHolder(binding.root) {
            fun bind() {
                itemView.setOnClickListener {
                    it.context.launchCustomTab("https://matsuridayo.github.io/nb4a-route/")
                }
            }
        }

        inner class RuleHolder(binding: LayoutRouteItemBinding) : RecyclerView.ViewHolder(binding.root) {

            lateinit var rule: RuleEntity
            val profileName = binding.profileName
            val profileType = binding.profileType
            val routeOutbound = binding.routeOutbound
            val editButton = binding.edit
            val shareLayout = binding.share
            val enableSwitch = binding.enable

            fun bind(ruleEntity: RuleEntity) {
                rule = ruleEntity
                profileName.text = rule.displayName()
                profileType.text = rule.mkSummary()
                routeOutbound.text = rule.displayOutbound()
                itemView.setOnClickListener {
                    enableSwitch.performClick()
                }
                enableSwitch.setOnCheckedChangeListener(null)
                enableSwitch.isChecked = rule.enabled
                val targetRuleId = ruleEntity.id
                enableSwitch.setOnCheckedChangeListener { _, isChecked ->
                    ruleEntity.enabled = isChecked
                    val generation = toggleQueue.recordToggle(targetRuleId, isChecked)
                    runOnDefaultDispatcher {
                        val persisted = toggleQueue.persistIfLatest(targetRuleId, generation) { id, finalState ->
                            SagerDatabase.rulesDao.updateEnabled(id, finalState)
                        }
                        if (persisted) {
                            onMainDispatcher {
                                if (isAdded) needReload()
                            }
                        }
                    }
                }
                editButton.setOnClickListener {
                    startActivity(Intent(it.context, RouteSettingsActivity::class.java).apply {
                        putExtra(RouteSettingsActivity.EXTRA_ROUTE_ID, rule.id)
                    })
                }
            }
        }

    }

}

internal class SerializedRuleToggleQueue(
    private val dbWriteMutex: Mutex = Mutex(),
) {
    private val stateLock = Any()
    private val latestGenerationByRule = HashMap<Long, Long>()
    private val latestStateByRule = HashMap<Long, Boolean>()

    fun recordToggle(ruleId: Long, enabled: Boolean): Long = synchronized(stateLock) {
        val nextGeneration = (latestGenerationByRule[ruleId] ?: 0L) + 1L
        latestGenerationByRule[ruleId] = nextGeneration
        latestStateByRule[ruleId] = enabled
        nextGeneration
    }

    suspend fun persistIfLatest(
        ruleId: Long,
        generation: Long,
        persist: suspend (ruleId: Long, enabled: Boolean) -> Unit,
    ): Boolean = dbWriteMutex.withLock {
        val finalState = synchronized(stateLock) {
            if (latestGenerationByRule[ruleId] != generation) {
                return@withLock false
            }
            latestStateByRule[ruleId] ?: return@withLock false
        }
        persist(ruleId, finalState)
        true
    }
}