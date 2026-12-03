package dev.aurolink.app.settings

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.SwitchPreferenceCompat
import dev.aurolink.app.BuildConfig
import dev.aurolink.app.R

class SettingsActivity : AppCompatActivity() {

    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(dev.aurolink.app.RussianLocale.wrap(newBase))
        dev.aurolink.app.RussianLocale.applyToActivity(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val oledBlack = Color.parseColor("#06080B")
        val cardColor = Color.parseColor("#11141A")
        val cardStroke = Color.parseColor("#1E242E")

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            setBackgroundColor(oledBlack)
        }

        // Top OLED header bar matching MainActivity typography
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(12))
        }
        val backBtn = TextView(this).apply {
            text = "←"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTextColor(Color.parseColor("#E5EBF2"))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(cardColor)
                setStroke(dp(1), cardStroke)
            }
            contentDescription = getString(R.string.back_button)
            isClickable = true
            isFocusable = true
            setOnClickListener { finish() }
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(14) }
        }
        header.addView(backBtn)

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = getString(R.string.tile_settings)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            letterSpacing = -0.02f
            setTextColor(Color.parseColor("#F5F7FA"))
        })
        titleCol.addView(TextView(this).apply {
            text = getString(R.string.settings_auto_subtitle)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(Color.parseColor("#7E8897"))
            setPadding(0, dp(2), 0, 0)
        })
        header.addView(titleCol)
        container.addView(header)

        val fragmentHost = FrameLayout(this).apply {
            id = R.id.settings_fragment_container
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        container.addView(fragmentHost)

        val versionFooter = TextView(this).apply {
            text = "${getString(R.string.app_name)} v${BuildConfig.VERSION_NAME}"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor("#5B6574"))
            setPadding(dp(16), dp(10), dp(16), dp(16))
        }
        container.addView(versionFooter)

        setContentView(container)

        if (savedInstanceState == null) {
            supportFragmentManager
                .beginTransaction()
                .replace(fragmentHost.id, RootPreferenceFragment())
                .commit()
        }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    class RootPreferenceFragment : PreferenceFragmentCompat() {

        // Changing audio route on a live AA session triggers a clean reconnect so AA re-negotiates sinks.
        private val videoSettingKeys = setOf("aa_audio_route")

        private val prefsListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key in videoSettingKeys) {
                val reconnect = dev.aurolink.app.aa.AaReconnectBus.onVideoSettingsChanged
                if (reconnect != null) {
                    Toast.makeText(requireContext(), R.string.settings_reconnecting, Toast.LENGTH_SHORT).show()
                    reconnect()
                }
            }
        }

        override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
            super.onViewCreated(view, savedInstanceState)
            view.setBackgroundColor(Color.parseColor("#06080B"))
            setDivider(null)
            listView?.apply {
                clipToPadding = false
                val pad = TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_DIP,
                    6f,
                    resources.displayMetrics,
                ).toInt()
                setPadding(pad, 0, pad, pad * 2)
            }
        }

        override fun onResume() {
            super.onResume()
            preferenceManager.sharedPreferences?.registerOnSharedPreferenceChangeListener(prefsListener)
            findPreference<SwitchPreferenceCompat>("debug_mode")?.isChecked =
                AppSettings.debugMode(requireContext())
        }

        override fun onPause() {
            preferenceManager.sharedPreferences?.unregisterOnSharedPreferenceChangeListener(prefsListener)
            super.onPause()
        }

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            setPreferencesFromResource(R.xml.root_preferences, rootKey)
            bindPreferences()
        }

        private fun bindPreferences() {
            findPreference<Preference>("accessibility_service_shortcut")?.setOnPreferenceClickListener {
                dev.aurolink.app.accessibility.HeadUnitServerLauncher.openAccessibilitySettings(requireContext())
                true
            }
            findPreference<Preference>("developer_tools")?.setOnPreferenceClickListener {
                startActivity(Intent(requireContext(), dev.aurolink.app.diagnostics.DeveloperToolsActivity::class.java))
                true
            }
            findPreference<Preference>("check_for_updates_now")?.setOnPreferenceClickListener {
                dev.aurolink.app.update.UpdateChecker.checkNow(requireContext(), manual = true)
                true
            }
            findPreference<SwitchPreferenceCompat>("debug_mode")?.isChecked =
                AppSettings.debugMode(requireContext())
        }
    }
}
