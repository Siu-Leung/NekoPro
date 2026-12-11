package moe.matsuri.nb4a.ui

import android.content.Context
import android.util.AttributeSet
import android.view.View
import androidx.preference.PreferenceViewHolder
import io.nekohasekai.sagernet.R

class LongClickMenuPreference
@JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyle: Int = R.attr.dropdownPreferenceStyle
) : SimpleMenuPreference(context, attrs, defStyle, 0) {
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
