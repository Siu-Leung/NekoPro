package moe.matsuri.nb4a.ui

import android.content.Context
import android.util.AttributeSet
import android.view.View
import androidx.preference.ListPreference
import androidx.preference.PreferenceViewHolder
import io.nekohasekai.sagernet.R

class LongClickListPreference
@JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyle: Int = R.attr.dropdownPreferenceStyle
) : ListPreference(context, attrs, defStyle, 0) {
    private var mLongClickListener: View.OnLongClickListener? = null
    private var boundItemView: java.lang.ref.WeakReference<View>? = null

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        val itemView: View = holder.itemView
        val listener = mLongClickListener
        LongClickPreferenceViewOwner.bind(
            owner = this,
            previousView = boundItemView?.get(),
            itemView = itemView,
            longClickListener = listener?.let {
                View.OnLongClickListener { view ->
                    mLongClickListener?.onLongClick(view) ?: true
                }
            },
        )
        boundItemView = if (listener != null) java.lang.ref.WeakReference(itemView) else null
    }

    override fun onDetached() {
        LongClickPreferenceViewOwner.clearIfOwned(this, boundItemView?.get())
        boundItemView = null
        super.onDetached()
    }

    fun setOnLongClickListener(longClickListener: View.OnLongClickListener) {
        val wasNull = this.mLongClickListener == null
        this.mLongClickListener = longClickListener
        if (wasNull) notifyChanged()
    }

}

internal class ViewListenerOwnershipTracker<V : Any, O : Any> {
    private val ownerMap = java.util.WeakHashMap<V, java.lang.ref.WeakReference<O>>()

    fun bind(
        owner: O,
        previousView: V?,
        itemView: V,
        hasListener: Boolean,
        applyListener: (V) -> Unit,
        clearListener: (V) -> Unit,
    ) {
        if (previousView != null && previousView !== itemView) {
            clearIfOwned(owner, previousView, clearListener)
        }
        if (hasListener) {
            applyListener(itemView)
            ownerMap[itemView] = java.lang.ref.WeakReference(owner)
        } else if (ownerMap.remove(itemView) != null) {
            clearListener(itemView)
        }
    }

    fun clearIfOwned(
        owner: O,
        view: V?,
        clearListener: (V) -> Unit,
    ) {
        if (view != null && ownerMap[view]?.get() === owner) {
            clearListener(view)
            ownerMap.remove(view)
        }
    }

    internal fun ownerOf(view: V): O? = ownerMap[view]?.get()
}

internal object LongClickPreferenceViewOwner {
    private val tracker = ViewListenerOwnershipTracker<View, Any>()

    fun bind(
        owner: Any,
        previousView: View?,
        itemView: View,
        longClickListener: View.OnLongClickListener?,
    ) {
        tracker.bind(
            owner = owner,
            previousView = previousView,
            itemView = itemView,
            hasListener = longClickListener != null,
            applyListener = { it.setOnLongClickListener(longClickListener) },
            clearListener = { it.setOnLongClickListener(null) },
        )
    }

    fun clearIfOwned(owner: Any, view: View?) {
        tracker.clearIfOwned(owner, view) { it.setOnLongClickListener(null) }
    }
}
