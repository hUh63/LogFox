package com.f0x1d.logfox.adb

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import com.f0x1d.logfox.databinding.ItemAdbStepBinding
import com.google.android.material.color.MaterialColors

/**
 * Timeline adapter for the Stellar-style wireless ADB setup screen.
 *
 * The list has at most a handful of rows, so a plain `notifyDataSetChanged` on every step update
 * is cheaper than diffing; the activity replaces the whole immutable list when a step changes.
 */
class AdbStepAdapter : RecyclerView.Adapter<AdbStepAdapter.StepViewHolder>() {

    private val steps = ArrayList<AdbSetupStep>()

    fun submit(newSteps: List<AdbSetupStep>) {
        if (sameContent(newSteps)) return

        // Same rows, exactly one of them changed: rebind that row only. notifyDataSetChanged
        // detached and re-created every row (inside a ScrollView this also re-measures the whole
        // card), which was visible as a flicker every time a step updated while the flow ran.
        if (newSteps.size == steps.size && newSteps.indices.all { newSteps[it].id == steps[it].id }) {
            var changedIndex = -1
            var changes = 0

            for (index in newSteps.indices) {
                if (!sameStep(steps[index], newSteps[index])) {
                    changedIndex = index
                    changes++
                }
            }

            if (changes == 1) {
                steps[changedIndex] = newSteps[changedIndex]
                notifyItemChanged(changedIndex)
                return
            }
        }

        steps.clear()
        steps.addAll(newSteps)
        notifyDataSetChanged()
    }

    /** Skips the rebind when only the same values were submitted again (polling updates). */
    private fun sameContent(newSteps: List<AdbSetupStep>): Boolean {
        if (newSteps.size != steps.size) return false

        for (index in newSteps.indices) {
            if (!sameStep(steps[index], newSteps[index])) return false
        }

        return true
    }

    private fun sameStep(old: AdbSetupStep, new: AdbSetupStep): Boolean =
        old.id == new.id && old.status == new.status && old.title == new.title &&
            old.description == new.description && old.iconRes == new.iconRes &&
            old.primaryAction?.label == new.primaryAction?.label &&
            old.secondaryAction?.label == new.secondaryAction?.label

    override fun getItemCount(): Int = steps.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): StepViewHolder =
        StepViewHolder(ItemAdbStepBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: StepViewHolder, position: Int) {
        holder.bind(steps[position])
    }

    class StepViewHolder(private val binding: ItemAdbStepBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(step: AdbSetupStep) {
            binding.adbStepTitle.text = step.title
            binding.adbStepDescription.text = step.description
            binding.adbStepDescription.isVisible = step.description.isNotEmpty()

            val running = step.status == AdbStepStatus.RUNNING

            binding.adbStepProgress.isVisible = running
            binding.adbStepProgress.setIndicatorColor(
                MaterialColors.getColor(binding.root, androidx.appcompat.R.attr.colorPrimary, 0xFF888888.toInt()),
            )
            binding.adbStepIcon.isVisible = !running

            binding.adbStepBadge.setCardBackgroundColor(badgeBackgroundFor(step.status))
            binding.adbStepTitle.setTextColor(titleColorFor(step.status))

            if (!running) {
                if (step.iconRes != 0) binding.adbStepIcon.setImageResource(step.iconRes)
                binding.adbStepIcon.imageTintList = ColorStateList.valueOf(iconTintFor(step.status))
            }

            val primary = step.primaryAction
            val secondary = step.secondaryAction

            binding.adbStepActions.isVisible = primary != null || secondary != null

            binding.adbStepPrimary.isVisible = primary != null
            binding.adbStepPrimary.text = primary?.label.orEmpty()
            binding.adbStepPrimary.setOnClickListener { primary?.onClick?.invoke() }

            binding.adbStepSecondary.isVisible = secondary != null
            binding.adbStepSecondary.text = secondary?.label.orEmpty()
            binding.adbStepSecondary.setOnClickListener { secondary?.onClick?.invoke() }
        }

        private fun badgeBackgroundFor(status: AdbStepStatus): Int = when (status) {
            AdbStepStatus.COMPLETED, AdbStepStatus.RUNNING ->
                color(com.google.android.material.R.attr.colorPrimaryContainer)

            AdbStepStatus.ERROR, AdbStepStatus.WARNING ->
                color(com.google.android.material.R.attr.colorErrorContainer)

            AdbStepStatus.PENDING -> color(com.google.android.material.R.attr.colorSurfaceVariant)
        }

        private fun iconTintFor(status: AdbStepStatus): Int = when (status) {
            AdbStepStatus.COMPLETED, AdbStepStatus.RUNNING ->
                color(com.google.android.material.R.attr.colorOnPrimaryContainer)

            AdbStepStatus.ERROR, AdbStepStatus.WARNING ->
                color(com.google.android.material.R.attr.colorOnErrorContainer)

            AdbStepStatus.PENDING -> color(com.google.android.material.R.attr.colorOnSurfaceVariant)
        }

        private fun titleColorFor(status: AdbStepStatus): Int = when (status) {
            AdbStepStatus.COMPLETED -> color(com.google.android.material.R.attr.colorOnSurface)
            AdbStepStatus.RUNNING -> color(androidx.appcompat.R.attr.colorPrimary)
            AdbStepStatus.ERROR, AdbStepStatus.WARNING -> color(androidx.appcompat.R.attr.colorError)
            AdbStepStatus.PENDING -> color(com.google.android.material.R.attr.colorOnSurfaceVariant)
        }

        private fun color(attr: Int): Int =
            MaterialColors.getColor(binding.root, attr, 0xFF888888.toInt())
    }
}
