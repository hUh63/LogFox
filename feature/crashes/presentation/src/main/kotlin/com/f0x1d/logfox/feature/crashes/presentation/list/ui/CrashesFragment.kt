package com.f0x1d.logfox.feature.crashes.presentation.list.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.OnBackPressedCallback
import com.f0x1d.logfox.core.ui.base.ext.bundleOf
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.hilt.navigation.fragment.hiltNavGraphViewModels
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.f0x1d.logfox.core.context.isHorizontalOrientation
import com.f0x1d.logfox.core.recycler.setupForWholeListUpdates
import com.f0x1d.logfox.core.tea.BaseStoreFragment
import com.f0x1d.logfox.core.ui.dialog.currentFragment
import com.f0x1d.logfox.core.ui.dialog.showAreYouSureClearDialog
import com.f0x1d.logfox.core.ui.dialog.showAreYouSureDeleteDialog
import com.f0x1d.logfox.core.ui.view.density.dpToPx
import com.f0x1d.logfox.core.ui.view.setThrottledClickListenerOn
import com.f0x1d.logfox.feature.crashes.presentation.R
import com.f0x1d.logfox.feature.crashes.presentation.common.adapter.CrashesAdapter
import com.f0x1d.logfox.feature.crashes.presentation.common.adapter.CrashesPagingFooter
import com.f0x1d.logfox.feature.crashes.presentation.common.adapter.CrashesPagingFooterAdapter
import com.f0x1d.logfox.feature.crashes.presentation.databinding.DialogSortingBinding
import com.f0x1d.logfox.feature.crashes.presentation.databinding.FragmentCrashesBinding
import com.f0x1d.logfox.feature.crashes.presentation.databinding.ItemSortBinding
import com.f0x1d.logfox.feature.crashes.presentation.list.CrashesCommand
import com.f0x1d.logfox.feature.crashes.presentation.list.CrashesSideEffect
import com.f0x1d.logfox.feature.crashes.presentation.list.CrashesState
import com.f0x1d.logfox.feature.crashes.presentation.list.CrashesViewModel
import com.f0x1d.logfox.feature.crashes.presentation.list.CrashesViewState
import com.f0x1d.logfox.feature.navigation.api.Directions
import com.f0x1d.logfox.feature.preferences.api.CrashesSort
import com.f0x1d.logfox.feature.strings.Strings
import com.f0x1d.logfox.core.ui.dialog.showCallbackDialog
import com.google.android.material.divider.MaterialDividerItemDecoration
import com.google.android.material.search.SearchView
import com.google.android.material.snackbar.Snackbar
import dagger.hilt.android.AndroidEntryPoint
import dev.chrisbanes.insetter.applyInsetter

@AndroidEntryPoint
internal class CrashesFragment :
    BaseStoreFragment<
        FragmentCrashesBinding,
        CrashesViewState,
        CrashesState,
        CrashesCommand,
        CrashesSideEffect,
        CrashesViewModel,
        >() {

    override val viewModel by hiltNavGraphViewModels<CrashesViewModel>(Directions.crashesFragment)

    private val adapter = CrashesAdapter(
        click = {
            send(
                CrashesCommand.CrashClicked(
                    crashId = it.lastCrashId,
                    count = it.count,
                    packageName = it.packageName,
                    appName = it.appName,
                ),
            )
        },
        delete = {
            showAreYouSureDeleteDialog { context ->
                context.currentFragment<CrashesFragment>()?.submit(CrashesCommand.DeleteCrashesByPackageName(it.packageName))
            }
        },
    )
    private val searchedAdapter = CrashesAdapter(
        click = {
            send(CrashesCommand.SearchedCrashClicked(it.lastCrashId))
        },
        delete = {
            showAreYouSureDeleteDialog { context ->
                context.currentFragment<CrashesFragment>()?.submit(CrashesCommand.DeleteCrash(it.lastCrashId))
            }
        },
    )

    // The paging footers are rows of their own instead of extra items of CrashesAdapter, so the
    // diffing of the crash rows is untouched by them
    private val footerAdapter = CrashesPagingFooterAdapter {
        send(CrashesCommand.LoadMoreCrashes)
    }
    private val searchedFooterAdapter = CrashesPagingFooterAdapter {
        send(CrashesCommand.LoadMoreSearchedCrashes)
    }

    private val closeSearchOnBackPressedCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            binding.searchView.hide()
        }
    }

    override fun inflateBinding(inflater: LayoutInflater, container: ViewGroup?) = FragmentCrashesBinding.inflate(inflater, container, false)

    override fun FragmentCrashesBinding.onViewCreated(view: View, savedInstanceState: Bundle?) {
        crashesRecycler.applyInsetter {
            type(navigationBars = true) {
                padding(vertical = requireContext().isHorizontalOrientation)
            }
        }
        searchedCrashesRecycler.applyInsetter {
            type(navigationBars = true) {
                padding(vertical = requireContext().isHorizontalOrientation)
            }
            type(ime = true) {
                padding(vertical = requireContext().isHorizontalOrientation)
            }
        }

        searchBar.menu.apply {
            setThrottledClickListenerOn(R.id.sort_item) {
                showSortDialog()
            }
            setThrottledClickListenerOn(R.id.blacklist_item) {
                send(CrashesCommand.OpenBlacklist)
            }
            setThrottledClickListenerOn(R.id.dropbox_item) {
                send(CrashesCommand.SyncDropbox)
            }
            setThrottledClickListenerOn(R.id.clear_item) {
                showAreYouSureClearDialog { context ->
                    context.currentFragment<CrashesFragment>()?.submit(CrashesCommand.ClearCrashes)
                }
            }
        }

        searchView.apply {
            editText.doAfterTextChanged { text ->
                send(CrashesCommand.UpdateQuery(text?.toString().orEmpty()))
            }

            addTransitionListener { _, _, newState ->
                closeSearchOnBackPressedCallback.isEnabled =
                    newState == SearchView.TransitionState.SHOWN
            }
        }

        crashesRecycler.apply {
            layoutManager = LinearLayoutManager(requireContext())

            // A whole new snapshot per query/sort: no layout pass per submission and no
            // cross-fade of the rows whose count changed (see the helper's KDoc)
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

            adapter = ConcatAdapter(this@CrashesFragment.adapter, footerAdapter)

            // The list is paged: one page is on screen and the next one is only read when the
            // user reaches the end of what is loaded
            addOnScrollListener(loadMoreListener { requestNextPage(footerAdapter.footer, CrashesCommand.LoadMoreCrashes) })
        }

        searchedCrashesRecycler.apply {
            layoutManager = LinearLayoutManager(requireContext())
            setupForWholeListUpdates()

            adapter = ConcatAdapter(searchedAdapter, searchedFooterAdapter)

            addOnScrollListener(
                loadMoreListener {
                    requestNextPage(searchedFooterAdapter.footer, CrashesCommand.LoadMoreSearchedCrashes)
                },
            )
        }

        requireActivity().onBackPressedDispatcher.apply {
            addCallback(viewLifecycleOwner, closeSearchOnBackPressedCallback)
        }
    }

    override fun render(state: CrashesViewState) {
        // Before the first snapshot the screen is "loading", not "no crashes": the empty-state
        // placeholder was shown for the frames it takes the database to answer
        binding.crashesLoading.isVisible = !state.loaded

        binding.placeholderLayout.root.isVisible = state.loaded && state.crashes.isEmpty()

        adapter.submitList(state.crashes)
        searchedAdapter.submitList(state.searchedCrashes)

        footerAdapter.submit(
            CrashesPagingFooter.of(
                rows = state.crashes.size,
                hasMore = state.hasMore,
                loading = state.loadingMore,
            ),
        )
        searchedFooterAdapter.submit(
            CrashesPagingFooter.of(
                rows = state.searchedCrashes.size,
                hasMore = state.searchedHasMore,
                loading = state.searchedLoadingMore,
            ),
        )

        // Without this the search panel was simply blank, indistinguishable from "loading"
        // ...and with it the placeholder used to show for every query that had not been answered
        // yet, so it now waits for the database like the main list does
        binding.searchedCrashesPlaceholder.isVisible =
            state.searchedLoaded && state.searchedCrashes.isEmpty() && !state.query.isNullOrBlank()
    }

    override fun handleSideEffect(sideEffect: CrashesSideEffect) {
        when (sideEffect) {
            is CrashesSideEffect.NavigateToCrashDetails -> {
                findNavController().navigate(
                    resId = Directions.action_crashesFragment_to_crashDetailsFragment,
                    args = bundleOf("crash_id" to sideEffect.crashId),
                )
            }

            is CrashesSideEffect.NavigateToAppCrashes -> {
                findNavController().navigate(
                    resId = Directions.action_crashesFragment_to_appCrashesFragment,
                    args = bundleOf(
                        "package_name" to sideEffect.packageName,
                        "app_name" to sideEffect.appName,
                    ),
                )
            }

            is CrashesSideEffect.NavigateToBlacklist -> {
                findNavController().navigate(Directions.action_crashesFragment_to_appsPickerFragment)
            }

            is CrashesSideEffect.ShowMessage -> {
                Snackbar.make(binding.root, sideEffect.text, Snackbar.LENGTH_LONG).show()
            }

            // Business logic side effects are handled by EffectHandler
            else -> Unit
        }
    }

    private fun showSortDialog() {
        requireContext().showCallbackDialog(
            tag = "crashes_sort_dialog",
            configure = { context, _, builder ->
                val inflater = LayoutInflater.from(context)
                val dialogBinding = DialogSortingBinding.inflate(inflater)
                // The spec survives a rotation while this fragment does not: resolve the
                // current instance instead of reading state from the captured one
                val currentState = context.currentFragment<CrashesFragment>()?.viewModel?.state?.value

                CrashesSort.entries.map { type ->
                    ItemSortBinding.inflate(inflater).root.apply {
                        id = SORT_BUTTON_IDS.getValue(type)
                        text = context.getString(type.titleRes)
                        tag = type
                    }
                }.forEach { button ->
                    dialogBinding.rgSorting.apply {
                        addView(button)

                        if (button.tag == currentState?.currentSort) {
                            check(button.id)
                        }
                    }
                }

                dialogBinding.reverseSwitch.isChecked = currentState?.sortInReversedOrder ?: false

                builder
                    .setTitle(Strings.sort)
                    .setView(dialogBinding.root)
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        // Read from the widgets: their state is restored from the saved
                        // instance Bundle, so a rotation does not lose an unconfirmed choice
                        val checked = dialogBinding.rgSorting
                            .findViewById<View>(dialogBinding.rgSorting.checkedRadioButtonId)
                            ?.tag as? CrashesSort

                        context.currentFragment<CrashesFragment>()?.submit(
                            CrashesCommand.UpdateSort(
                                sortType = checked ?: currentState?.currentSort ?: return@setPositiveButton,
                                sortInReversedOrder = dialogBinding.reverseSwitch.isChecked,
                            ),
                        )
                    }
            },
        )
    }

    /**
     * Asks for the next page only when the list says there is one and none is on its way.
     *
     * The reducer drops a request in both cases anyway; checking here keeps a fling - the scroll
     * callback fires for every frame it moves - from pushing a command into the store per frame.
     */
    private fun requestNextPage(footer: CrashesPagingFooter, command: CrashesCommand) {
        if (footer.canLoadMore) send(command)
    }

    /**
     * Asks for the next page when the last visible row is within [LOAD_MORE_DISTANCE] rows of
     * the end of the list.
     *
     * A paging library is not a dependency: the list grows by widening its read window, so all
     * that is needed is a hint. The hint is allowed to be noisy - a fling calls it on every
     * scroll step - because the state drops a request while one is on its way
     * (`loadingMore`) or when the database has nothing left (`hasMore`).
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
        // Stable ids: View.generateViewId() on every configure gave new ids after a rotation, so
        // the dialog's saved instance state (keyed by id) never matched and the unconfirmed
        // radio choice was lost despite the restore path
        val SORT_BUTTON_IDS = CrashesSort.entries.associateWith { View.generateViewId() }

        /** Rows still ahead of the viewport that make the list ask for its next page. */
        const val LOAD_MORE_DISTANCE = 5
    }
}
