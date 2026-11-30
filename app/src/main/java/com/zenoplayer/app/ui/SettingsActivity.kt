package com.zenoplayer.app.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.zenoplayer.app.ui.FullScreenActivity
import com.zenoplayer.app.Prefs
import com.zenoplayer.app.R
import com.zenoplayer.app.data.DeviceStorage
import com.zenoplayer.app.update.UpdateChecker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Settings (prototype §6): playback engine, auto-resume, auto-skip,
 * equalizer, night mode, network options, API keys, update check,
 * self-test, error reporting.
 */
class SettingsActivity : FullScreenActivity() {

    /** Back from the system All-files-access page: refresh the
     *  storage section (folder path + button visibility). */
    private val allFilesSettingsLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        refreshStorageSection()
    }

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
                if (file == null) {
                    Toast.makeText(
                        this@SettingsActivity, R.string.update_download_failed,
                        Toast.LENGTH_SHORT
                    ).show()
                    return@launch
                }
                // M11: verify the signature BEFORE any install, then
                // ask the user to confirm. A mismatched signature
                // (tampered / wrong-source APK) is refused outright.
                if (!UpdateChecker.verifyApkSignature(this@SettingsActivity, file)) {
                    Toast.makeText(
                        this@SettingsActivity, R.string.update_signature_failed,
                        Toast.LENGTH_LONG
                    ).show()
                    return@launch
                }
                androidx.appcompat.app.AlertDialog.Builder(this@SettingsActivity)
                    .setTitle(getString(R.string.update_confirm_title, info.versionName))
                    .setMessage(
                        getString(R.string.update_confirm_message, info.versionName)
                    )
                    .setPositiveButton(R.string.update_install) { _, _ ->
                        UpdateChecker.install(this@SettingsActivity, file)
                    }
                    .setNegativeButton(R.string.update_later, null)
                    .show()
            }
        }

        findViewById<Button>(R.id.btnSelfTest).setOnClickListener {
            startActivity(Intent(this, SelfTestActivity::class.java))
        }

        refreshStorageSection()

        findViewById<Button>(R.id.btnBackupNow).setOnClickListener {
            lifecycleScope.launch(Dispatchers.IO) {
                val file = DeviceStorage.backupDatabase(this@SettingsActivity)
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        this@SettingsActivity,
                        if (file != null) {
                            getString(R.string.storage_backup_done, file.name)
                        } else {
                            getString(R.string.storage_backup_failed)
                        },
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }

        findViewById<Button>(R.id.btnAllFilesAccess).setOnClickListener {
            try {
                val intent = Intent(
                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION
                ).apply { data = Uri.parse("package:$packageName") }
                allFilesSettingsLauncher.launch(intent)
            } catch (_: Exception) {
                Toast.makeText(
                    this, R.string.storage_all_files_granted, Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    /**
     * Storage section (rule 12-د): shows the active data folder and
     * lets the user grant all-files access later, politely, from
     * Settings — the button hides itself once access is granted.
     */
    private fun refreshStorageSection() {
        findViewById<TextView>(R.id.storagePathText).text =
            getString(R.string.storage_folder, DeviceStorage.root(this).absolutePath)
        findViewById<Button>(R.id.btnAllFilesAccess).visibility =
            if (DeviceStorage.hasAllFilesAccess(this)) View.GONE else View.VISIBLE
    }

    private fun bindSwitch(id: Int, initial: Boolean, onChange: (Boolean) -> Unit) {
        val sw = findViewById<Switch>(id)
        sw.isChecked = initial
        sw.setOnCheckedChangeListener { _, checked -> onChange(checked) }
    }
}
