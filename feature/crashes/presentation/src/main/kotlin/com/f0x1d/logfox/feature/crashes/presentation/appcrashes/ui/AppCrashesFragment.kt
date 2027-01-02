package com.f0x1d.logfox.feature.crashes.presentation.appcrashes.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import com.f0x1d.logfox.core.ui.base.ext.bundleOf
import androidx.core.view.isVisible
import androidx.fragment.app.viewModels
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.f0x1d.logfox.core.recycler.setupForWholeListUpdates
import com.f0x1d.logfox.core.tea.BaseStoreFragment
import com.f0x1d.logfox.core.ui.dialog.currentFragment
import com.f0x1d.logfox.core.ui.dialog.showAreYouSureDeleteDialog
import com.f0x1d.logfox.core.ui.view.density.dpToPx
import com.f0x1d.logfox.core.ui.view.setupBackButtonForNavController
import com.f0x1d.logfox.feature.crashes.presentation.appcrashes.AppCrashesCommand
import com.f0x1d.logfox.feature.crashes.presentation.appcrashes.AppCrashesSideEffect
import com.f0x1d.logfox.feature.crashes.presentation.appcrashes.AppCrashesState
import com.f0x1d.logfox.feature.crashes.presentation.appcrashes.AppCrashesViewModel
import com.f0x1d.logfox.feature.crashes.presentation.appcrashes.AppCrashesViewState
import com.f0x1d.logfox.feature.crashes.presentation.common.adapter.CrashesAdapter
import com.f0x1d.logfox.feature.crashes.presentation.common.adapter.CrashesPagingFooter
import com.f0x1d.logfox.feature.crashes.presentation.common.adapter.CrashesPagingFooterAdapter
import com.f0x1d.logfox.feature.crashes.presentation.databinding.FragmentAppCrashesBinding
import com.f0x1d.logfox.feature.navigation.api.Directions
import com.google.android.material.divider.MaterialDividerItemDecoration
import dagger.hilt.android.AndroidEntryPoint
import dev.chrisbanes.insetter.applyInsetter

@AndroidEntryPoint
internal class AppCrashesFragment :
    BaseStoreFragment<
        FragmentAppCrashesBinding,
        AppCrashesViewState,
        AppCrashesState,
        AppCrashesCommand,
        AppCrashesSideEffect,
        AppCrashesViewModel,
        >() {

    override val viewModel by viewModels<AppCrashesViewModel>()

    private val adapter = CrashesAdapter(
        click = {
            send(AppCrashesCommand.CrashClicked(it.lastCrashId))
        },
        delete = {
            showAreYouSureDeleteDialog { context ->
                context.currentFragment<AppCrashesFragment>()?.submit(AppCrashesCommand.DeleteCrash(it.lastCrashId))
            }
        },
    )

    // A row of its own instead of an extra item of CrashesAdapter, so the diffing of the crash
    // rows is untouched by it
    private val footerAdapter = CrashesPagingFooterAdapter {
        send(AppCrashesCommand.LoadMore)
    }

    override fun inflateBinding(inflater: LayoutInflater, container: ViewGroup?) = FragmentAppCrashesBinding.inflate(inflater, container, false)

    override fun FragmentAppCrashesBinding.onViewCreated(view: View, savedInstanceState: Bundle?) {
        crashesRecycler.applyInsetter {
            type(navigationBars = true) {
                padding(vertical = true)
            }
        }

        toolbar.setupBackButtonForNavController()

        crashesRecycler.apply {
            layoutManager = LinearLayoutManager(requireContext())

            // The list is replaced as a whole: no layout pass per submission, no row cross-fade
            setupForWholeListUpdates()

            addItemDecoration(
                MaterialDividerItemDecoration(
                    requireContext(),
                    LinearLayoutManager.VERTICAL,
                ).apply {
                    dividerInsetStart = 80.dpToPx.toInt()
                    dividerInsetEnd = 10.dpToPx.toInt()
                    isLastItemDecorated = false
                },
            )

            adapter = ConcatAdapter(this@AppCrashesFragment.adapter, footerAdapter)

            // The list is paged like the crash list: the first frame reads one page of this
            // package's crashes and the next one only when the user reaches the end
            addOnScrollListener(loadMoreListener { requestNextPage() })
        }
    }

    override fun render(state: AppCrashesViewState) {
        binding.toolbar.title = state.appName ?: state.packageName

        // Before the first snapshot the screen is "loading", not "no crashes"
        binding.crashesLoading.isVisible = !state.loaded

        // Deleting the last crash of an app left a completely blank screen
        binding.crashesPlaceholder.isVisible = state.loaded && state.crashes.isEmpty()

        adapter.submitList(state.crashes)

        footerAdapter.submit(
            CrashesPagingFooter.of(
                rows = state.crashes.size,
                hasMore = state.hasMore,
                loading = state.loadingMore,
            ),
        )
    }

    override fun handleSideEffect(sideEffect: AppCrashesSideEffect) {
        when (sideEffect) {
            is AppCrashesSideEffect.NavigateToCrashDetails -> {
                findNavController().navigate(
                    resId = Directions.action_appCrashesFragment_to_crashDetailsFragment,
                    args = bundleOf("crash_id" to sideEffect.crashId),
                )
            }

            // Business logic side effects are handled by EffectHandler
            else -> Unit
        }
    }

    /**
     * Asks for the next page only when the list says there is one and none is on its way.
     *
     * The reducer drops a request in both cases anyway; checking here keeps a fling - the scroll
     * callback fires for every frame it moves - from pushing a command into the store per frame.
     */
    private fun requestNextPage() {
        if (footerAdapter.footer.canLoadMore) send(AppCrashesCommand.LoadMore)
    }

    /**
     * Asks for the next page when the last visible row is within [LOAD_MORE_DISTANCE] rows of
     * the end of the list.
     *
     * Same hint as the crash list uses: no paging library takes part, the list grows by widening
     * its read window, and the state drops a request while one is on its way (`loadingMore`) or
     * when the package has nothing left (`hasMore`).
     */
    private fun loadMoreListener(onEndReached: () -> Unit) = object : RecyclerView.OnScrollListener() {
        override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
            val layoutManager = recyclerView.layoutManager as? LinearLayoutManager ?: return
            val items = recyclerView.adapter?.itemCount ?: 0

            if (items == 0) return

            if (layoutManager.findLastVisibleItemPosition() >= items - LOAD_MORE_DISTANCE) {
                onEndReached()
            }
        }
    }

    private companion object {
        /** Rows still ahead of the viewport that make the list ask for its next page. */
        const val LOAD_MORE_DISTANCE = 5
    }
}
