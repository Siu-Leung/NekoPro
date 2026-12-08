/*
 * Copyright (C) 2020 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package moe.matsuri.nb4a.ui

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Spinner
import androidx.core.content.ContextCompat
import androidx.preference.DropDownPreference
import androidx.preference.PreferenceViewHolder
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.ktx.getColorAttr

/**
 * Bend [DropDownPreference] to support
 * [Simple Menus](https://material.google.com/components/menus.html#menus-behavior).
 */


open class SimpleMenuPreference
@JvmOverloads constructor(
    context: Context?,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = androidx.preference.R.attr.dropdownPreferenceStyle,
    defStyleRes: Int = 0
) : DropDownPreference(context!!, attrs, defStyleAttr, defStyleRes) {

    private lateinit var mAdapter: SimpleMenuAdapter

    private var isUpdatingDynamicEntries = false

    private fun ensureValuePresent(candidate: String?) {
        if (isUpdatingDynamicEntries || candidate.isNullOrEmpty()) return
        val currentValues = entryValues ?: return
        val currentEntries = entries ?: return
        if (currentEntries.size != currentValues.size) return
        if (currentValues.any { it?.toString() == candidate }) return
        isUpdatingDynamicEntries = true
        try {
            val mergedEntries = Array<CharSequence>(currentEntries.size + 1) { idx ->
                if (idx < currentEntries.size) currentEntries[idx] else candidate
            }
            val mergedValues = Array<CharSequence>(currentValues.size + 1) { idx ->
                if (idx < currentValues.size) currentValues[idx] else candidate
            }
            super.setEntries(mergedEntries)
            super.setEntryValues(mergedValues)
        } finally {
            isUpdatingDynamicEntries = false
        }
    }

    override fun setEntries(entries: Array<out CharSequence>?) {
        super.setEntries(entries)
        ensureValuePresent(value)
    }

    override fun setEntryValues(entryValues: Array<out CharSequence>?) {
        super.setEntryValues(entryValues)
        ensureValuePresent(value)
    }

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        ensureValuePresent(value)
        super.onBindViewHolder(holder)
        val mSpinner = holder.itemView.findViewById<Spinner>(R.id.spinner)
        mSpinner.layoutParams.width = ViewGroup.LayoutParams.WRAP_CONTENT
    }

    override fun createAdapter(): ArrayAdapter<CharSequence?> {
        mAdapter = SimpleMenuAdapter(getContext(), R.layout.simple_menu_dropdown_item)
        return mAdapter
    }

    override fun setValue(value: String?) {
        ensureValuePresent(value)
        super.setValue(value)
        if (::mAdapter.isInitialized) {
            mAdapter.currentPosition = entryValues?.indexOfFirst { it?.toString() == value } ?: -1
            mAdapter.notifyDataSetChanged()
        }
    }

    private class SimpleMenuAdapter(context: Context, resource: Int) :
        ArrayAdapter<CharSequence?>(context, resource) {

        var currentPosition = -1

        override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view: View = super.getDropDownView(position, convertView, parent)
            val isSelected = position == currentPosition
            view.setBackgroundColor(
                ContextCompat.getColor(
                    context,
                    if (isSelected) R.color.surge_surface_subtle else R.color.surge_surface
                )
            )
            (view as? android.widget.TextView)?.setTextColor(
                if (isSelected) context.getColorAttr(R.attr.primaryOrTextPrimary)
                else ContextCompat.getColor(context, R.color.surge_text_primary)
            )
            return view
        }
    }
}