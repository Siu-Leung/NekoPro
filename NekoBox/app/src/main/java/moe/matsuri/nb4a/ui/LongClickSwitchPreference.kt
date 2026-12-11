package moe.matsuri.nb4a.ui

import android.content.Context
import android.util.AttributeSet
import android.view.View
import androidx.core.content.res.TypedArrayUtils
import androidx.preference.PreferenceViewHolder
import androidx.preference.R
import androidx.preference.SwitchPreference

class LongClickSwitchPreference
@JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = TypedArrayUtils.getAttr(
        context, R.attr.switchPreferenceStyle, android.R.attr.switchPreferenceStyle
    ), defStyleRes: Int = 0
) : SwitchPreference(
    context, attrs, defStyleAttr, defStyleRes
) {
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
