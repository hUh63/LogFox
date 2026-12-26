package com.f0x1d.logfox.feature.preferences.presentation.ui.settings.ui

import android.os.Bundle
import android.text.InputType
import android.view.View
import androidx.fragment.app.viewModels
import androidx.preference.Preference
import com.f0x1d.logfox.core.compat.monetAvailable
import com.f0x1d.logfox.core.context.catchingNotNumber
import com.f0x1d.logfox.core.context.isHorizontalOrientation
import com.f0x1d.logfox.core.context.isOrientationManagedBySystem
import com.f0x1d.logfox.core.context.toast
import com.f0x1d.logfox.core.tea.BaseStorePreferenceFragment
import com.f0x1d.logfox.core.ui.icons.Icons
import com.f0x1d.logfox.core.ui.preference.setupAsEditTextPreference
import com.f0x1d.logfox.core.ui.preference.setupAsListPreference
import com.f0x1d.logfox.core.ui.view.setupBackButtonForNavController
import com.f0x1d.logfox.feature.preferences.api.OrientationMode
import com.f0x1d.logfox.feature.preferences.api.data.LogsSettingsRepository
import com.f0x1d.logfox.feature.preferences.presentation.R
import com.f0x1d.logfox.feature.preferences.presentation.fillWithStrings
import com.f0x1d.logfox.feature.preferences.presentation.ui.settings.PreferencesUICommand
import com.f0x1d.logfox.feature.preferences.presentation.ui.settings.PreferencesUISideEffect
import com.f0x1d.logfox.feature.preferences.presentation.ui.settings.PreferencesUIState
import com.f0x1d.logfox.feature.preferences.presentation.ui.settings.PreferencesUIViewModel
import com.f0x1d.logfox.feature.preferences.presentation.ui.settings.PreferencesUIViewState
import com.f0x1d.logfox.feature.strings.Strings
import com.google.android.material.appbar.MaterialToolbar
import com.f0x1d.logfox.core.ui.dialog.currentFragment
import com.f0x1d.logfox.core.ui.dialog.showCallbackDialog
import dagger.hilt.android.AndroidEntryPoint
import dev.chrisbanes.insetter.applyInsetter

@AndroidEntryPoint
internal class PreferencesUIFragment :
    BaseStorePreferenceFragment<
        PreferencesUIViewState,
        PreferencesUIState,
        PreferencesUICommand,
        PreferencesUISideEffect,
        PreferencesUIViewModel,
        >() {
    override val viewModel by viewModels<PreferencesUIViewModel>()

    private val filledThemeSettings by lazy {
        intArrayOf(
            Strings.follow_system,
            Strings.light,
            Strings.dark,
        ).fillWithStrings(requireContext())
    }

    private val filledOrientationSettings by lazy {
        OrientationMode.entries
            .map { it.titleRes }
            .toIntArray()
            .fillWithStrings(requireContext())
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        addPreferencesFromResource(R.xml.settings_ui)

        findPreference<Preference>("pref_night_theme")?.apply {
            setupAsListPreference(
                setupDialog = { setIcon(Icons.ic_dialog_theme) },
                items = filledThemeSettings,
                selected = { context ->
                    context.currentFragment<PreferencesUIFragment>()?.viewModel?.state?.value?.nightTheme
                        ?.coerceAtLeast(0) ?: 0
                },
                onSelected = { context, index ->
                    context.currentFragment<PreferencesUIFragment>()?.submit(PreferencesUICommand.NightThemeChanged(index))
                },
            )
        }

        findPreference<Preference>("pref_orientation_mode")?.apply {
            setupAsListPreference(
                setupDialog = { setIcon(Icons.ic_dialog_orientation) },
                items = filledOrientationSettings,
                selected = { context ->
                    context.currentFragment<PreferencesUIFragment>()?.viewModel?.state?.value
                        ?.orientationMode?.ordinal ?: OrientationMode.SENSOR.ordinal
                },
                onSelected = { context, index ->
                    val mode = OrientationMode.entries.getOrNull(index)
                    if (mode != null) {
                        context.currentFragment<PreferencesUIFragment>()
                            ?.submit(PreferencesUICommand.OrientationModeChanged(mode))
                    }
                },
            )
        }

        findPreference<Preference>("pref_monet_enabled")?.apply {
            isVisible = monetAvailable
            setOnPreferenceChangeListener { _, _ ->
                send(PreferencesUICommand.MonetEnabledChanged)
                true
            }
        }

        findPreference<Preference>("pref_date_format")?.apply {
            setupAsEditTextPreference(
                setupViews = { it.textLayout.setHint(Strings.date_format) },
                setupDialog = { setIcon(Icons.ic_dialog_date_format) },
                get = { viewModel.state.value.dateFormat },
                save = { context, value ->
                    context.currentFragment<PreferencesUIFragment>()?.submit(PreferencesUICommand.DateFormatChanged(value))
                },
            )
        }

        findPreference<Preference>("pref_time_format")?.apply {
            setupAsEditTextPreference(
                setupViews = { it.textLayout.setHint(Strings.time_format) },
                setupDialog = { setIcon(Icons.ic_dialog_time_format) },
                get = { viewModel.state.value.timeFormat },
                save = { context, value ->
                    context.currentFragment<PreferencesUIFragment>()?.submit(PreferencesUICommand.TimeFormatChanged(value))
                },
            )
        }

        findPreference<Preference>("pref_logs_format")?.setOnPreferenceClickListener {
            requireContext().showCallbackDialog(
                tag = "logs_format_dialog",
                configure = { context, _, builder ->
                    builder
                        .setTitle(Strings.logs_format)
                        .setIcon(Icons.ic_dialog_list)
                        .setMultiChoiceItems(
                            intArrayOf(
                                Strings.date,
                                Strings.time,
                                Strings.uid,
                                Strings.pid,
                                Strings.tid,
                                Strings.package_name,
                                Strings.tag,
                                Strings.content,
                            ).fillWithStrings(context),
                            context.currentFragment<PreferencesUIFragment>()?.viewModel?.state?.value?.run {
                                booleanArrayOf(
                                    showLogDate,
                                    showLogTime,
                                    showLogUid,
                                    showLogPid,
                                    showLogTid,
                                    showLogPackage,
                                    showLogTag,
                                    showLogContent,
                                )
                            } ?: BooleanArray(8),
                        ) { _, which, checked ->
                            // Every toggle is stored immediately, so the restored dialog
                            // reflects the current format after a rotation
                            context.currentFragment<PreferencesUIFragment>()?.submit(
                                PreferencesUICommand.LogsFormatChanged(which, checked),
                            )
                        }
                        .setPositiveButton(Strings.close, null)
                },
            )
            true
        }

        findPreference<Preference>("pref_logs_update_interval")?.apply {
            setupAsEditTextPreference(
                setupViews = {
                    it.textLayout.setHint(Strings.in_ms)
                    it.text.inputType = InputType.TYPE_CLASS_NUMBER
                },
                setupDialog = { setIcon(Icons.ic_dialog_timer) },
                get = {
                    viewModel.state.value.logsUpdateInterval
                        .toString()
                },
                save = { context, value ->
                    context.catchingNotNumber {
                        context.currentFragment<PreferencesUIFragment>()?.submit(
                            PreferencesUICommand.LogsUpdateIntervalChanged(value?.toLong()),
                        )
                    }
                },
            )
        }

        findPreference<Preference>("pref_logs_text_size")?.apply {
            setupAsEditTextPreference(
                setupViews = { it.text.inputType = InputType.TYPE_CLASS_NUMBER },
                setupDialog = { setIcon(Icons.ic_dialog_text_fields) },
                get = {
                    viewModel.state.value.logsTextSize
                        .toString()
                },
                save = { context, value ->
                    context.catchingNotNumber {
                        context.currentFragment<PreferencesUIFragment>()?.submit(
                            PreferencesUICommand.LogsTextSizeChanged(value?.toInt()),
                        )
                    }
                },
            )
        }

        findPreference<Preference>("pref_logs_display_limit")?.apply {
            setupAsEditTextPreference(
                setupViews = {
                    it.textLayout.setHint(Strings.logs_display_limit_unlimited_hint)
                    it.text.inputType = InputType.TYPE_CLASS_NUMBER
                },
                setupDialog = { setIcon(Icons.ic_dialog_eye) },
                get = {
                    viewModel.state.value.logsDisplayLimit
                        .toString()
                },
                save = { context, value ->
                    context.catchingNotNumber {
                        // "No limit" (the default) is 0 - typed as 0 or left empty. Anything
                        // else is a custom cap, stored as typed: there is no artificial upper
                        // bound anymore, the old clamp to [1000, default * 2] silently rewrote
                        // every larger value back onto the default.
                        //
                        // The rules, in one place:
                        //  * negative        -> rejected with a message (a limit below zero has
                        //                       no meaning, and it must not silently become
                        //                       "unlimited" either)
                        //  * 1 .. 99         -> rejected with a message: a custom cap below
                        //                       MIN_CUSTOM_LOGS_DISPLAY_LIMIT lines is never what
                        //                       the user meant, and it would make the list look
                        //                       broken rather than filtered
                        //  * 0 / blank       -> unlimited
                        //  * >= 100          -> that exact cap
                        val typed = value?.trim().orEmpty()
                        val parsed = if (typed.isEmpty()) {
                            LogsSettingsRepository.LOGS_DISPLAY_LIMIT_UNLIMITED
                        } else {
                            typed.toInt()
                        }

                        when {
                            parsed < LogsSettingsRepository.LOGS_DISPLAY_LIMIT_UNLIMITED ->
                                context.toast(Strings.logs_display_limit_negative)

                            parsed in 1 until MIN_CUSTOM_LOGS_DISPLAY_LIMIT -> context.toast(
                                context.getString(
                                    Strings.logs_display_limit_too_small,
                                    MIN_CUSTOM_LOGS_DISPLAY_LIMIT,
                                ),
                            )

                            else -> context.currentFragment<PreferencesUIFragment>()?.submit(
                                PreferencesUICommand.LogsDisplayLimitChanged(parsed),
                            )
                        }
                    }
                },
            )
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        view.findViewById<MaterialToolbar>(R.id.toolbar).apply {
            setTitle(Strings.ui)
            setupBackButtonForNavController()
        }

        listView.apply {
            clipToPadding = false
            applyInsetter {
                type(navigationBars = true) {
                    padding(vertical = requireContext().isHorizontalOrientation)
                }
            }
        }
    }

    override fun render(state: PreferencesUIViewState) {
        findPreference<Preference>("pref_night_theme")?.summary =
            filledThemeSettings.getOrNull(state.nightTheme) ?: getString(Strings.follow_system)
        findPreference<Preference>("pref_orientation_mode")?.apply {
            val managedBySystem = context?.isOrientationManagedBySystem == true
            isEnabled = !managedBySystem
            summary = if (managedBySystem) {
                getString(Strings.orientation_system_managed_hint)
            } else {
                filledOrientationSettings.getOrNull(state.orientationMode.ordinal)
                    ?: getString(state.orientationMode.titleRes)
            }
        }
        findPreference<Preference>("pref_date_format")?.summary = state.dateFormat
        findPreference<Preference>("pref_time_format")?.summary = state.timeFormat
        findPreference<Preference>("pref_logs_update_interval")?.summary =
            state.logsUpdateInterval.toString()
        findPreference<Preference>("pref_logs_text_size")?.summary = state.logsTextSize.toString()
        findPreference<Preference>("pref_logs_display_limit")?.apply {
            // 0 is not a line count, it is "no limit" - showing "0" read as "the list is
            // always empty"
            summary = if (state.logsDisplayLimit <= 0) {
                // The buffer still enforces a heap budget (LogsBufferDataSourceImpl), so
                // "unlimited" means "as many lines as fit in memory", not "until OOM"
                getString(Strings.logs_display_limit_unlimited_memory)
            } else {
                state.logsDisplayLimit.toString()
            }
        }
    }

    override fun handleSideEffect(sideEffect: PreferencesUISideEffect) {
        when (sideEffect) {
            is PreferencesUISideEffect.RecreateActivity -> {
                requireActivity().recreate()
            }

            // Business logic side effects - handled by EffectHandler
            else -> {
                Unit
            }
        }
    }

    private companion object {
        /**
         * Smallest custom cap the dialog accepts. Anything below it is rejected with a message
         * instead of being stored: the default is "no limit" (0), so a tiny positive number is
         * either a typo or a misunderstanding, and a 20-line list looks like a broken screen.
         */
        const val MIN_CUSTOM_LOGS_DISPLAY_LIMIT = 100
    }
}
