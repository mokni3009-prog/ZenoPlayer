package com.zenoplayer.app.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.zenoplayer.app.ui.FullScreenActivity
import com.zenoplayer.app.Prefs
import com.zenoplayer.app.R
import com.zenoplayer.app.update.UpdateChecker
import kotlinx.coroutines.launch

/**
 * Settings (prototype §6): playback engine, auto-resume, auto-skip,
 * equalizer, night mode, network options, API keys, update check,
 * self-test, error reporting.
 */
class SettingsActivity : FullScreenActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        // Engine
        val spinner = findViewById<Spinner>(R.id.spinnerEngine)
        val adapter = ArrayAdapter.createFromResource(
            this, R.array.engine_options,
            android.R.layout.simple_spinner_item
        ).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        spinner.adapter = adapter
        val values = resources.getStringArray(R.array.engine_values)
        spinner.setSelection(values.indexOf(Prefs.defaultEngine).coerceAtLeast(0))
        spinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long
            ) {
                Prefs.defaultEngine = values[position]
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }

        // DNS (plan 12-ج): Cloudflare (default) or Google — applies
        // to the next request, no restart (DnsConfig reads Prefs per lookup).
        val dnsSpinner = findViewById<Spinner>(R.id.spinnerDns)
        val dnsAdapter = ArrayAdapter.createFromResource(
            this, R.array.dns_options,
            android.R.layout.simple_spinner_item
        ).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        dnsSpinner.adapter = dnsAdapter
        val dnsValues = resources.getStringArray(R.array.dns_values)
        dnsSpinner.setSelection(dnsValues.indexOf(Prefs.dnsProvider).coerceAtLeast(0))
        dnsSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long
            ) {
                Prefs.dnsProvider = dnsValues[position]
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }

        bindSwitch(R.id.switchResume, Prefs.autoResume) { Prefs.autoResume = it }
        bindSwitch(R.id.switchSkipIntro, Prefs.skipIntro) { Prefs.skipIntro = it }
        bindSwitch(R.id.switchSkipOutro, Prefs.skipOutro) { Prefs.skipOutro = it }
        bindSwitch(R.id.switchAutoNext, Prefs.autoNextEpisode) { Prefs.autoNextEpisode = it }
        bindSwitch(R.id.switchEqualizer, Prefs.equalizerEnabled) { Prefs.equalizerEnabled = it }
        bindSwitch(R.id.switchNightMode, Prefs.nightMode) { Prefs.nightMode = it }
        bindSwitch(R.id.switchSubDl, Prefs.subtitleDownload) { Prefs.subtitleDownload = it }
        bindSwitch(R.id.switchCast, Prefs.castEnabled) { Prefs.castEnabled = it }
        bindSwitch(R.id.switchErrorReporting, Prefs.errorReporting) { Prefs.errorReporting = it }

        val osKey = findViewById<EditText>(R.id.editOpenSubtitlesKey)
        osKey.setText(Prefs.openSubtitlesKey)
        osKey.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) Prefs.openSubtitlesKey = osKey.text.toString().trim()
        }
        val tmdbKey = findViewById<EditText>(R.id.editTmdbKey)
        tmdbKey.setText(Prefs.tmdbKey)
        tmdbKey.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) Prefs.tmdbKey = tmdbKey.text.toString().trim()
        }

        findViewById<TextView>(R.id.versionText).text =
            getString(R.string.version_format, UpdateChecker.currentVersion(this))

        findViewById<Button>(R.id.btnCheckUpdate).setOnClickListener {
            lifecycleScope.launch {
                val current = UpdateChecker.currentVersion(this@SettingsActivity)
                val info = UpdateChecker.check(current)
                if (info == null) {
                    Toast.makeText(
                        this@SettingsActivity, R.string.update_none, Toast.LENGTH_SHORT
                    ).show()
                    return@launch
                }
                Toast.makeText(
                    this@SettingsActivity,
                    getString(R.string.update_available, info.versionName),
                    Toast.LENGTH_LONG
                ).show()
                val file = UpdateChecker.download(this@SettingsActivity, info.apkUrl) {}
                if (file != null) UpdateChecker.install(this@SettingsActivity, file)
                else Toast.makeText(
                    this@SettingsActivity, R.string.update_download_failed,
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        findViewById<Button>(R.id.btnSelfTest).setOnClickListener {
            startActivity(Intent(this, SelfTestActivity::class.java))
        }
    }

    private fun bindSwitch(id: Int, initial: Boolean, onChange: (Boolean) -> Unit) {
        val sw = findViewById<Switch>(id)
        sw.isChecked = initial
        sw.setOnCheckedChangeListener { _, checked -> onChange(checked) }
    }
}
