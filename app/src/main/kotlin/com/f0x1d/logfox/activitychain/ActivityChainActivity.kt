package com.f0x1d.logfox.activitychain

import android.os.Bundle
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.f0x1d.logfox.databinding.ActivityActivityChainBinding
import com.f0x1d.logfox.feature.strings.Strings
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import java.util.Locale
import javax.inject.Inject

/**
 * The screen of the activity chain: first the packages that have one, then the chain of the
 * package that was tapped.
 *
 * The screen owns no state beyond which package is open and what is in the filter box - every
 * row comes from [ActivityChainStore], so leaving and re-entering (or rotating) shows the same
 * chains instead of an empty list. Both steps live in this one activity: going back from a
 * chain returns to the package list, and only a second back leaves the screen.
 */
@AndroidEntryPoint
class ActivityChainActivity : AppCompatActivity() {

    private companion object {
        const val KEY_QUERY = "query"
        const val KEY_PACKAGE = "package"
    }

    @Inject
    lateinit var store: ActivityChainStore

    private lateinit var binding: ActivityActivityChainBinding

    private val packageAdapter = ActivityChainPackageAdapter(::openPackage)

    private val hopAdapter = ActivityChainHopAdapter()

    private var selectedPackage: String? = null

    private var lastPackages: List<ActivityChainPackageSummary> = emptyList()

    private var query: String = ""

    private var backCallback: OnBackPressedCallback? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        binding = ActivityActivityChainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // targetSdk 36 draws edge-to-edge: the last row and the empty-state hint of both lists
        // would sit under the gesture bar (the sibling links/sensitive screens do the same)
        ViewCompat.setOnApplyWindowInsetsListener(binding.activityChainContent) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.updatePadding(bottom = bars.bottom)
            insets
        }

        binding.activityChainToolbar.setNavigationOnClickListener {
            onBackPressedDispatcher.onBackPressed()
        }

        binding.activityChainPackagesList.layoutManager = LinearLayoutManager(this)
        binding.activityChainPackagesList.adapter = packageAdapter
        binding.activityChainHopsList.layoutManager = LinearLayoutManager(this)
        binding.activityChainHopsList.adapter = hopAdapter

        query = savedInstanceState?.getString(KEY_QUERY).orEmpty()
        selectedPackage = savedInstanceState?.getString(KEY_PACKAGE)

        binding.activityChainSearch.setText(query)
        binding.activityChainSearch.doAfterTextChanged { text ->
            query = text?.toString().orEmpty().trim()

            render()
        }

        binding.activityChainClearButton.setOnClickListener { clearCurrent() }

        backCallback = object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                navigateUp()
            }
        }
        onBackPressedDispatcher.addCallback(this, backCallback!!)
        // The chains only exist while something follows the log stream: the screen is the one
        // that makes sure that is running (the application and the MCP tool do the same)
        store.start()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                store.packages.collect { summaries ->
                    lastPackages = summaries

                    render()
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)

        outState.putString(KEY_QUERY, binding.activityChainSearch.text?.toString().orEmpty())
        outState.putString(KEY_PACKAGE, selectedPackage)
    }

    private fun openPackage(summary: ActivityChainPackageSummary) {
        selectedPackage = summary.packageName

        render()

        binding.activityChainHopsList.scrollToPosition(0)
    }

    /** One level back: from a chain to the package list, from the list out of the screen. */
    private fun navigateUp() {
        if (selectedPackage != null) {
            selectedPackage = null

            render()

            return
        }

        // Let this screen's own back handler (and through it the parent Activity) take over
        // instead of finishing this Activity directly; disabling the callback here avoids
        // re-entering navigateUp() in a loop.
        val callback = backCallback
        if (callback != null && callback.isEnabled) {
            callback.isEnabled = false
        }
        onBackPressedDispatcher.onBackPressed()
    }

    private fun clearCurrent() {
        val packageName = selectedPackage

        if (packageName == null) {
            store.clear()
        } else {
            store.clear(packageName)

            // The package the screen was showing is gone: the list is the only thing left to see
            selectedPackage = null
        }

        render()
    }

    private fun render() {
        val packageName = selectedPackage

        if (packageName == null) renderPackages() else renderChain(packageName)
    }

    private fun renderPackages() {
        binding.activityChainPackagesContainer.isVisible = true
        binding.activityChainHopsContainer.isVisible = false
        binding.activityChainSearch.isVisible = true
        binding.activityChainHint.isVisible = true

        binding.activityChainToolbar.title = getString(Strings.activity_chain_title)
        binding.activityChainClearButton.setText(Strings.activity_chain_clear_all)

        val filter = query.lowercase(Locale.ROOT)
        val shown = if (filter.isEmpty()) {
            lastPackages
        } else {
            lastPackages.filter { summary ->
                summary.packageName.lowercase(Locale.ROOT).contains(filter)
            }
        }

        packageAdapter.submitList(shown)

        binding.activityChainEmpty.isVisible = shown.isEmpty()
        binding.activityChainStats.text = getString(
            Strings.activity_chain_stats,
            lastPackages.size,
            store.hopCount(),
        )
    }

    private fun renderChain(packageName: String) {
        binding.activityChainPackagesContainer.isVisible = false
        binding.activityChainHopsContainer.isVisible = true
        binding.activityChainSearch.isVisible = false
        binding.activityChainHint.isVisible = false

        binding.activityChainToolbar.title = packageName
        binding.activityChainClearButton.setText(Strings.activity_chain_clear_package)

        val hops = store.chain(packageName)

        hopAdapter.submitList(hops)

        binding.activityChainHopsEmpty.isVisible = hops.isEmpty()
        binding.activityChainStats.text =
            getString(Strings.activity_chain_stats_package, packageName, hops.size)
    }
}
