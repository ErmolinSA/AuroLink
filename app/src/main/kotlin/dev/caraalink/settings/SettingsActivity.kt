package dev.caraalink.settings

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import dev.caraalink.R
import dev.caraalink.video.CarHomePresentation

class SettingsActivity : AppCompatActivity() {
    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(dev.caraalink.RussianLocale.wrap(newBase))
        dev.caraalink.RussianLocale.applyToActivity(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            supportFragmentManager
                .beginTransaction()
                .replace(android.R.id.content, RootPreferenceFragment())
                .commit()
        }
    }

    class RootPreferenceFragment : PreferenceFragmentCompat() {

        // AA has no mid-session resolution/DPI renegotiation (confirmed --
        // see claude/roadmap.md): the only way a changed setting here takes
        // effect on an already-running AA session is a full reconnect,
        // which CarSession arms dev.caraalink.aa.AaReconnectBus to do.
        private val videoSettingKeys = setOf(
            "car_orientation", "video_resolution_mode", "video_resolution_custom_width",
            "video_resolution_custom_height", "video_frame_rate", "video_dpi_auto", "video_dpi_manual",
            "aa_auto_crop", "video_downscale_720p", "aa_direct_h264", "aa_transparent_mode",
            "debug_overlay", "aa_fill_mode", "aa_audio_route",
        )
        private var suppressReconnectListener = false

        private val prefsListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (suppressReconnectListener) return@OnSharedPreferenceChangeListener
            if (key == "aa_direct_h264" && AppSettings.aaDirectH264(requireContext())) {
                dev.caraalink.aa.PassthroughCircuitBreaker.reset(requireContext())
            }
            if (key in videoSettingKeys) {
                updateDpiSummary()
                val reconnect = dev.caraalink.aa.AaReconnectBus.onVideoSettingsChanged
                if (reconnect != null) {
                    Toast.makeText(requireContext(), R.string.settings_reconnecting, Toast.LENGTH_SHORT).show()
                    reconnect()
                }
            }
        }

        override fun onResume() {
            super.onResume()
            preferenceManager.sharedPreferences?.registerOnSharedPreferenceChangeListener(prefsListener)
        }

        override fun onPause() {
            preferenceManager.sharedPreferences?.unregisterOnSharedPreferenceChangeListener(prefsListener)
            super.onPause()
        }

        private val pickBackground = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@registerForActivityResult
            val ctx = requireContext().applicationContext
            Thread {
                // Downscale so a 50 MP photo doesn't blow up memory on every car connect.
                val ok = runCatching {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
                    var sample = 1
                    while (bounds.outWidth / sample > 2560 || bounds.outHeight / sample > 2560) sample *= 2
                    val bmp = ctx.contentResolver.openInputStream(uri)?.use {
                        BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
                    } ?: error("decode failed")
                    CarHomePresentation.backgroundFile(ctx).outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
                }.isSuccess
                activity?.runOnUiThread {
                    Toast.makeText(
                        ctx,
                        if (ok) R.string.settings_background_set else R.string.settings_background_error,
                        Toast.LENGTH_SHORT,
                    ).show()
                    if (isAdded) updateBackgroundSummary()
                }
            }.start()
        }

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            setPreferencesFromResource(dev.caraalink.R.xml.root_preferences, rootKey)
            bindPreferences()
        }

        private fun bindPreferences() {
            updateDpiSummary()

            listOf(
                "video_resolution_custom_width",
                "video_resolution_custom_height",
                "video_bitrate_kbps",
                "video_dpi_manual",
            ).forEach { key ->
                findPreference<androidx.preference.EditTextPreference>(key)?.setOnBindEditTextListener { editText ->
                    editText.inputType = android.text.InputType.TYPE_CLASS_NUMBER
                }
            }

            findPreference<Preference>("accessibility_service_shortcut")?.setOnPreferenceClickListener {
                dev.caraalink.accessibility.HeadUnitServerLauncher.openAccessibilitySettings(requireContext())
                true
            }

            findPreference<Preference>("car_background")?.setOnPreferenceClickListener {
                pickBackground.launch(arrayOf("image/*"))
                true
            }
            findPreference<Preference>("car_background_reset")?.setOnPreferenceClickListener {
                CarHomePresentation.backgroundFile(requireContext()).delete()
                updateBackgroundSummary()
                true
            }
            findPreference<Preference>("connection_diagnostics")?.setOnPreferenceClickListener {
                startActivity(Intent(requireContext(), dev.caraalink.diagnostics.ConnectionDiagnosticsActivity::class.java))
                true
            }
            findPreference<Preference>("developer_tools")?.setOnPreferenceClickListener {
                startActivity(Intent(requireContext(), dev.caraalink.diagnostics.DeveloperToolsActivity::class.java))
                true
            }
            findPreference<Preference>("notification_access")?.setOnPreferenceClickListener {
                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                true
            }
            findPreference<Preference>("car_profiles")?.setOnPreferenceClickListener {
                showCarProfilesDialog()
                true
            }
            findPreference<Preference>("check_for_updates_now")?.setOnPreferenceClickListener {
                dev.caraalink.update.UpdateChecker.checkNow(requireContext(), manual = true)
                true
            }
            updateBackgroundSummary()
            findPreference<androidx.preference.SwitchPreferenceCompat>("debug_mode")?.isChecked =
                AppSettings.debugMode(requireContext())
        }

        private fun showCarProfilesDialog() {
            val context = requireContext()
            val profiles = CarProfiles.listProfiles(context)
            val items = (profiles + getString(R.string.settings_add_profile)).toTypedArray()
            android.app.AlertDialog.Builder(context)
                .setTitle(R.string.pref_car_profiles_title)
                .setItems(items) { _, index ->
                    if (index == profiles.size) {
                        promptSaveProfile()
                    } else {
                        showProfileActionsDialog(profiles[index])
                    }
                }
                .setNegativeButton(R.string.action_close, null)
                .show()
        }

        private fun promptSaveProfile() {
            val context = requireContext()
            val input = android.widget.EditText(context).apply { hint = getString(R.string.settings_profile_hint) }
            android.app.AlertDialog.Builder(context)
                .setTitle(R.string.settings_save_current_as)
                .setView(input)
                .setPositiveButton(R.string.action_save) { _, _ ->
                    val name = input.text.toString().trim()
                    if (name.isNotEmpty()) {
                        CarProfiles.saveProfile(context, name)
                        Toast.makeText(context, getString(R.string.settings_profile_saved, name), Toast.LENGTH_SHORT).show()
                    }
                }
                .setNegativeButton(R.string.action_cancel, null)
                .show()
        }

        private fun showProfileActionsDialog(name: String) {
            val context = requireContext()
            android.app.AlertDialog.Builder(context)
                .setTitle(name)
                .setItems(arrayOf(getString(R.string.action_load), getString(R.string.action_delete))) { _, which ->
                    if (which == 0) {
                        suppressReconnectListener = true
                        try {
                            CarProfiles.loadProfile(context, name)
                        } finally {
                            suppressReconnectListener = false
                        }
                        preferenceScreen = null
                        addPreferencesFromResource(dev.caraalink.R.xml.root_preferences)
                        bindPreferences()
                        Toast.makeText(context, getString(R.string.settings_profile_loaded, name), Toast.LENGTH_SHORT).show()
                        val reconnect = dev.caraalink.aa.AaReconnectBus.onVideoSettingsChanged
                        if (reconnect != null) {
                            Toast.makeText(context, R.string.settings_reconnecting, Toast.LENGTH_SHORT).show()
                            reconnect()
                        }
                    } else {
                        CarProfiles.deleteProfile(context, name)
                        Toast.makeText(context, getString(R.string.settings_profile_deleted, name), Toast.LENGTH_SHORT).show()
                    }
                }
                .setNegativeButton(R.string.action_cancel, null)
                .show()
        }

        private fun updateBackgroundSummary() {
            val set = CarHomePresentation.backgroundFile(requireContext()).exists()
            findPreference<Preference>("car_background")?.summary =
                getString(if (set) R.string.settings_background_custom else R.string.pref_background_summary)
            findPreference<Preference>("car_background_reset")?.isVisible = set
        }

        private fun updateDpiSummary() {
            val ctx = requireContext()
            val config = dev.caraalink.aa.AaServiceDiscovery.configFromSettings(ctx)
            findPreference<androidx.preference.SwitchPreferenceCompat>("video_dpi_auto")?.summary =
                getString(R.string.settings_dpi_auto_current, config.density)
            findPreference<Preference>("video_dpi_manual")?.summary =
                getString(R.string.settings_dpi_manual_current, AppSettings.manualVideoDpi(ctx))
        }
    }
}
