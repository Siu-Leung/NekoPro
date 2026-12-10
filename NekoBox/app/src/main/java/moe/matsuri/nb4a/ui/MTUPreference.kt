package moe.matsuri.nb4a.ui

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.Toast
import androidx.preference.ListPreference
import androidx.preference.PreferenceViewHolder
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.nekohasekai.sagernet.R

class MTUPreference
@JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyle: Int = R.attr.dropdownPreferenceStyle
) : ListPreference(context, attrs, defStyle, 0) {

    init {
        setSummaryProvider {
            value.toString()
        }
        dialogLayoutResource = R.layout.layout_mtu_help
    }

    private var boundItemView: java.lang.ref.WeakReference<View>? = null

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        val itemView: View = holder.itemView
        boundItemView?.get()?.takeIf { it !== itemView }?.setOnLongClickListener(null)
        itemView.setOnLongClickListener {
            val view = EditText(context).apply {
                inputType = EditorInfo.TYPE_CLASS_NUMBER
                setText(preferenceDataStore?.getString(key, "") ?: "")
            }

            MaterialAlertDialogBuilder(context).setTitle("MTU")
                .setView(view)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    val mtu = view.text?.toString()?.trim()?.toIntOrNull()
                    if (mtu == null || mtu < 1000 || mtu > 10000) {
                        Toast.makeText(context, "MTU must be between 1000 and 10000", Toast.LENGTH_SHORT).show()
                        return@setPositiveButton
                    }
                    val nextValue = mtu.toString()
                    if (callChangeListener(nextValue)) {
                        value = nextValue
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            true
        }
        boundItemView = java.lang.ref.WeakReference(itemView)
    }

    override fun onDetached() {
        boundItemView?.get()?.setOnLongClickListener(null)
        boundItemView = null
        super.onDetached()
    }

}
