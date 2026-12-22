package com.f0x1d.logfox.feature.dataviewer.presentation.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.viewModels
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.LinearLayoutManager
import com.f0x1d.logfox.core.recycler.setupForWholeListUpdates
import com.f0x1d.logfox.core.tea.BaseStoreFragment
import com.f0x1d.logfox.core.ui.view.setThrottledClickListener
import com.f0x1d.logfox.core.ui.view.setupBackButton
import com.f0x1d.logfox.feature.dataviewer.presentation.DataViewerCommand
import com.f0x1d.logfox.feature.dataviewer.presentation.DataViewerScreen
import com.f0x1d.logfox.feature.dataviewer.presentation.DataViewerSideEffect
import com.f0x1d.logfox.feature.dataviewer.presentation.DataViewerState
import com.f0x1d.logfox.feature.dataviewer.presentation.DataViewerViewState
import com.f0x1d.logfox.feature.dataviewer.presentation.DataViewerViewModel
import com.f0x1d.logfox.feature.dataviewer.presentation.common.adapter.DataViewerAdapter
import com.f0x1d.logfox.feature.dataviewer.presentation.databinding.FragmentDataViewerBinding
import com.f0x1d.logfox.feature.strings.Strings
import com.google.android.material.snackbar.Snackbar
import dagger.hilt.android.AndroidEntryPoint

/**
 * Database and SharedPreferences viewer.
 *
 * One screen, the state machine inside [DataViewerViewModel] switches the list between the
 * databases of this app, their tables and rows, the SharedPreferences files and the private
 * directories of another app (through the selected terminal). The toolbar arrow walks the
 * internal stack back and leaves the screen from the root.
 */
@AndroidEntryPoint
internal class DataViewerFragment :
    BaseStoreFragment<
        FragmentDataViewerBinding,
        DataViewerViewState,
        DataViewerState,
        DataViewerCommand,
        DataViewerSideEffect,
        DataViewerViewModel,
        >() {

    override val viewModel by viewModels<DataViewerViewModel>()

    private val adapter = DataViewerAdapter { row ->
        send(DataViewerCommand.ItemClicked(row.id))
    }

    private val exportLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("*/*"),
    ) { uri ->
        uri?.let { selected -> send(DataViewerCommand.ExportUriSelected(selected)) }
    }

    override fun inflateBinding(inflater: LayoutInflater, container: ViewGroup?) =
        FragmentDataViewerBinding.inflate(inflater, container, false)

    override fun FragmentDataViewerBinding.onViewCreated(view: View, savedInstanceState: Bundle?) {
        toolbar.setupBackButton { send(DataViewerCommand.BackClicked) }

        recycler.layoutManager = LinearLayoutManager(requireContext())
        // A page/table/screen is swapped as a whole: no layout pass per submission and no
        // cross-fade of the rows that stayed
        recycler.setupForWholeListUpdates()
        recycler.adapter = adapter

        packageInput.doAfterTextChanged { text ->
            send(DataViewerCommand.PackageNameChanged(text?.toString().orEmpty()))
        }

        // "/": loading the remote directory starts a terminal command, the pager buttons run a
        // database query and export opens a document picker - a double tap used to start each of
        // them twice (two terminal commands in flight, two pickers)
        loadRemoteButton.setThrottledClickListener { send(DataViewerCommand.LoadRemoteClicked) }
        previousButton.setThrottledClickListener { send(DataViewerCommand.PreviousPageClicked) }
        nextButton.setThrottledClickListener { send(DataViewerCommand.NextPageClicked) }
        exportButton.setThrottledClickListener { send(DataViewerCommand.ExportClicked) }
    }

    override fun render(state: DataViewerViewState) {
        binding.progress.isVisible = state.loading
        binding.packageLayout.isVisible = state.remoteInputVisible
        binding.loadRemoteButton.isVisible = state.remoteInputVisible
        binding.pager.isVisible = state.pagerVisible
        binding.previousButton.isEnabled = state.previousEnabled
        binding.nextButton.isEnabled = state.nextEnabled
        binding.exportButton.isVisible = state.exportVisible

        // Written only when it really differs: setText() always requests a layout pass, and
        // render() runs for every state change (a progress flip, an enabled flag, ...)
        val crumbs = breadcrumb(state)

        if (binding.breadcrumb.text != crumbs) {
            binding.breadcrumb.text = crumbs
        }

        // Only written back when it really differs: setText() re-enters the watcher above
        if (binding.packageInput.text?.toString().orEmpty() != state.packageName) {
            binding.packageInput.setText(state.packageName)
        }

        adapter.submitList(state.items)
        binding.placeholder.isVisible = state.items.isEmpty() && !state.loading
    }

    override fun handleSideEffect(sideEffect: DataViewerSideEffect) {
        when (sideEffect) {
            is DataViewerSideEffect.RequestExport -> exportLauncher.launch(sideEffect.suggestedName)

            is DataViewerSideEffect.NavigateBack -> findNavController().popBackStack()

            is DataViewerSideEffect.InvalidPackageName ->
                snackbar(getString(Strings.data_viewer_package_name_required))

            is DataViewerSideEffect.Exported -> snackbar(getString(Strings.data_viewer_exported))

            is DataViewerSideEffect.ShowError ->
                snackbar(sideEffect.message ?: getString(Strings.data_viewer_error))

            // The remaining ones are handled by DataViewerEffectHandler
            else -> Unit
        }
    }

    private fun breadcrumb(state: DataViewerViewState): String {
        val title = when (state.screen) {
            DataViewerScreen.Root -> Strings.data_viewer

            DataViewerScreen.Databases -> Strings.data_viewer_local_databases

            DataViewerScreen.Tables -> Strings.data_viewer_database

            DataViewerScreen.Rows -> Strings.data_viewer_table

            DataViewerScreen.SharedPreferences -> Strings.data_viewer_local_shared_preferences

            DataViewerScreen.Entries -> Strings.data_viewer_file

            DataViewerScreen.Remote -> Strings.data_viewer_remote
        }

        return (listOf(getString(title)) + state.path).joinToString(separator = " / ")
    }

    private fun snackbar(message: CharSequence) {
        Snackbar.make(binding.root, message, Snackbar.LENGTH_LONG).show()
    }
}
