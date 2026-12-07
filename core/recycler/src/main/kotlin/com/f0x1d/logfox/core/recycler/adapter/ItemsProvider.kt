package com.f0x1d.logfox.core.recycler.adapter

/**
 * The minimum an adapter has to expose so that a [com.f0x1d.logfox.core.recycler.viewholder.BaseViewHolder]
 * can resolve the item it is bound to.
 *
 * [BaseListAdapter] (the DiffUtil/ListAdapter based adapter) implements it, and so does
 * [BaseIncrementalAdapter], which tracks its rows itself and therefore never runs DiffUtil on
 * the main thread.
 */
interface ItemsProvider<T> {
    val currentList: List<T>
}
