package com.f0x1d.logfox.core.recycler.viewholder

import androidx.recyclerview.widget.RecyclerView
import androidx.viewbinding.ViewBinding
import com.f0x1d.logfox.core.recycler.adapter.BaseListAdapter
import com.f0x1d.logfox.core.recycler.adapter.ItemsProvider

abstract class BaseViewHolder<T, D : ViewBinding>(protected val binding: D) : RecyclerView.ViewHolder(binding.root) {

    /**
     * Rows of the hosting adapter.
     *
     * Two adapter flavours exist: the DiffUtil based [BaseListAdapter] and the diff-free
     * [com.f0x1d.logfox.core.recycler.adapter.BaseIncrementalAdapter], which tracks its own rows
     * and only exposes them through [ItemsProvider]. A holder has to resolve its item the same
     * way whichever one hosts it.
     */
    @Suppress("UNCHECKED_CAST")
    protected val elements: List<T>
        get() = when (val adapter = bindingAdapter) {
            is BaseListAdapter<*, *> -> (adapter as BaseListAdapter<T, D>).currentList
            is ItemsProvider<*> -> (adapter as ItemsProvider<T>).currentList
            else -> emptyList()
        }

    protected val currentItem: T? get() = elements.getOrNull(bindingAdapterPosition)

    protected abstract fun D.bindTo(data: T)
    protected open fun D.recycle() = Unit
    protected open fun D.detach() = Unit

    fun bindTo(data: T) = binding.bindTo(data)
    fun recycle() = binding.recycle()
    fun detach() = binding.detach()

    @Suppress("UNCHECKED_CAST")
    protected fun <R> adapter() = bindingAdapter as? R
}
