package com.f0x1d.logfox.feature.crashes.presentation.common.viewholder

import android.annotation.SuppressLint
import com.bumptech.glide.Glide
import com.f0x1d.logfox.core.recycler.viewholder.BaseViewHolder
import com.f0x1d.logfox.core.ui.glide.loadIcon
import com.f0x1d.logfox.core.ui.view.setThrottledClickListener
import com.f0x1d.logfox.feature.crashes.presentation.common.model.AppCrashesCountItem
import com.f0x1d.logfox.feature.crashes.presentation.databinding.ItemCrashBinding
import com.f0x1d.logfox.feature.strings.Strings

class CrashViewHolder(
    binding: ItemCrashBinding,
    click: (AppCrashesCountItem) -> Unit,
    delete: (AppCrashesCountItem) -> Unit,
) : BaseViewHolder<AppCrashesCountItem, ItemCrashBinding>(binding) {

    init {
        binding.apply {
            // A row opens the crash details and the trash opens a dialog: a fast double tap
            // pushed the screen twice / stacked two dialogs on top of each other
            root.setThrottledClickListener {
                click(currentItem ?: return@setThrottledClickListener)
            }
            deleteButton.setThrottledClickListener {
                delete(currentItem ?: return@setThrottledClickListener)
            }
        }
    }

    private var loadedPackage: String? = null

    @SuppressLint("SetTextI18n")
    override fun ItemCrashBinding.bindTo(data: AppCrashesCountItem) {
        // Glide request per bind made every scroll/partial refresh restart the icon load
        if (loadedPackage != data.packageName) {
            loadedPackage = data.packageName
            icon.loadIcon(data.packageName)
        }

        title.text = data.appName ?: data.packageName

        dateText.text = when (data.count) {
            1 -> "${data.crashType.readableName} • ${data.formattedDate}"

            else -> "${root.context.getString(
                Strings.crashes,
            )}: ${data.count} • ${data.packageName}"
        }
    }

    override fun ItemCrashBinding.recycle() {
        loadedPackage = null
        Glide.with(icon).clear(icon)
    }
}
