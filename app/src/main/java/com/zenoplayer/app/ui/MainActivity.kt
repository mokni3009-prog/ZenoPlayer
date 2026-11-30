package com.zenoplayer.app.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.zenoplayer.app.ui.FullScreenActivity
import com.zenoplayer.app.Prefs
import com.zenoplayer.app.R
import com.zenoplayer.app.ZenoPlayerApp
import com.zenoplayer.app.data.AppDatabase
import com.zenoplayer.app.data.ContentKind
import com.zenoplayer.app.data.DeviceStorage
import com.zenoplayer.app.data.LibraryItemEntity
import com.zenoplayer.app.data.MediaStoreRepository
import com.zenoplayer.app.data.SourceImporter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Library (prototype §1): hero Reprendre, 2:3 poster grid, search,
 * chips, 4 tabs (Vidéothèque / Zeno TV / Explorateur / Favoris).
 * The Zeno TV tab is the hub: Chaînes / Films / Séries (three
 * separate interfaces) + the user's lists. The + button opens
 * « Ajouter une liste » (m3u URL / local m3u file / m3u8 link /
 * Stalker MAC) or « Ouvrir un flux ».
 */
class MainActivity : FullScreenActivity() {

    private enum class Tab { LIBRARY, TV, EXPLORER, FAVORITES }

    private lateinit var dao: com.zenoplayer.app.data.LibraryDao
    private lateinit var db: com.zenoplayer.app.data.AppDatabase
    private lateinit var grid: RecyclerView
    private lateinit var emptyText: TextView
    private lateinit var resumeCard: View
    private lateinit var resumeTitle: TextView
    private lateinit var resumeProgress: ProgressBar
    private lateinit var chipsRow: LinearLayout

    private var currentTab = Tab.LIBRARY
    private var currentChip = "Tous"
    private var query = ""
    private var allItems: List<LibraryItemEntity> = emptyList()
    private var resumeItem: LibraryItemEntity? = null
    /**
     * P12 (Easy Xtream): "empty" is only shown AFTER the first
     * library load completes — before that the list is "loading",
     * not empty. Set once, in loadLibrary().
     */
    private var libraryLoaded = false

    /** Double-Back exit (root screen only): first Back shows a toast
     *  within a 2-second window; the second Back opens the exit
     *  confirmation. Back inside the app navigates normally. */
    private var lastBackPress = 0L
    /** P-085: debounce job for recording search history. */
    private var searchHistoryJob: kotlinx.coroutines.Job? = null

    private val posterAdapter = LibraryAdapter { item -> openItem(item) }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { loadLibrary() }

    /** Back from the system All-files-access page: apply whatever
     *  was granted (shared folder, or the app-specific fallback). */
    private val allFilesLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        ensureStorageReady()
        loadLibrary()
    }

    private val pickM3uLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        uri?.let { importLocalM3u(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        dao = AppDatabase.get(this).libraryDao()
        db = AppDatabase.get(this)

        grid = findViewById(R.id.posterGrid)
        emptyText = findViewById(R.id.emptyText)
        resumeCard = findViewById(R.id.resumeCard)
        resumeTitle = findViewById(R.id.resumeTitle)
        resumeProgress = findViewById(R.id.resumeProgress)
        chipsRow = findViewById(R.id.chipsRow)

        grid.layoutManager = GridLayoutManager(this, 3)
        grid.adapter = posterAdapter

        findViewById<View>(R.id.btnSettings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        findViewById<View>(R.id.btnAdd).setOnClickListener { showAddDialog() }
        findViewById<View>(R.id.tabLibrary).setOnClickListener { switchTab(Tab.LIBRARY) }
        findViewById<View>(R.id.tabTv).setOnClickListener { switchTab(Tab.TV) }
        findViewById<View>(R.id.tabExplorer).setOnClickListener { switchTab(Tab.EXPLORER) }
        findViewById<View>(R.id.tabFavorites).setOnClickListener { switchTab(Tab.FAVORITES) }
        resumeCard.setOnClickListener { resumeItem?.let { openItem(it) } }

        findViewById<EditText>(R.id.searchBox).addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {
                query = s?.toString().orEmpty()
                applyFilter()
                // P-085: record the query (≥2 chars, debounced 1 s)
                // in search history — the text only, never a URL.
                searchHistoryJob?.cancel()
                if (query.trim().length >= 2) {
                    searchHistoryJob = lifecycleScope.launch {
                        delay(1000)
                        try {
                            withContext(Dispatchers.IO) {
                                dao.upsertSearchHistory(
                                    com.zenoplayer.app.data.SearchHistoryEntity(
                                        query = query.trim(),
                                        lastUsedMs = System.currentTimeMillis()
                                    )
                                )
                                dao.pruneSearchHistory()
                            }
                        } catch (_: Exception) {
                        }
                    }
                }
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        buildChips()
        setupDoubleBackExit()
        requestPermissionsIfNeeded()
        loadLibrary()
    }

    /**
     * Final exit rule (root screen only — Vidéothèque):
     *  1st Back -> toast "Appuyez à nouveau pour quitter" (2 s window);
     *  2nd Back inside the window -> confirmation popup
     *  "Quitter Zeno Player ?" with Quitter / Annuler.
     *  First focus in the popup is "Annuler" (safe default).
     *  Back anywhere else in the app navigates back normally.
     */
    private fun setupDoubleBackExit() {
        onBackPressedDispatcher.addCallback(this) {
            val now = System.currentTimeMillis()
            if (now - lastBackPress <= 2000) {
                lastBackPress = 0L
                showExitDialog()
            } else {
                lastBackPress = now
                Toast.makeText(
                    this@MainActivity,
                    R.string.press_again_to_quit,
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun showExitDialog() {
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.quit_app_title)
            .setPositiveButton(R.string.quit) { _, _ -> finishAffinity() }
            .setNegativeButton(R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            // Safe default: first focus is "Annuler".
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.requestFocus()
        }
        dialog.show()
    }

    override fun onResume() {
        super.onResume()
        loadLibrary()
    }

    /**
     * First-launch storage onboarding (rule 12-د): explain in plain
     * words WHY the app needs file access BEFORE asking — to scan
     * the device's videos and to save the app's data in the
     * "Zeno Player" folder. "Plus tard" never blocks the app: the
     * library still loads and the app-specific folder is used.
     */
    private fun requestPermissionsIfNeeded() {
        if (!Prefs.storageOnboardingDone) {
            AlertDialog.Builder(this)
                .setTitle(R.string.storage_title)
                .setMessage(R.string.storage_explain)
                .setPositiveButton(R.string.storage_allow) { _, _ ->
                    Prefs.storageOnboardingDone = true
                    requestMediaPermission()
                    requestAllFilesAccess()
                }
                .setNegativeButton(R.string.storage_later) { _, _ ->
                    Prefs.storageOnboardingDone = true
                    ensureStorageReady()
                    loadLibrary()
                }
                .setCancelable(false)
                .show()
            return
        }
        requestMediaPermission()
        ensureStorageReady()
    }

    /** READ_MEDIA_VIDEO (13+) / READ_EXTERNAL_STORAGE (older) for
     *  scanning videos — plus WRITE on Android 8 and older, where it
     *  is still needed to create the shared folder. */
    private fun requestMediaPermission() {
        val perms = when {
            Build.VERSION.SDK_INT >= 33 ->
                arrayOf(Manifest.permission.READ_MEDIA_VIDEO)
            Build.VERSION.SDK_INT <= 28 ->
                arrayOf(
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
                )
            else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) !=
                PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) permissionLauncher.launch(missing.toTypedArray())
    }

    /**
     * All-files access (Android 11+): opens the system Settings page
     * where the user grants it. If the device has no such page, or
     * the user denies it, the app-specific folder is used instead —
     * the app keeps working either way.
     */
    private fun requestAllFilesAccess() {
        if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) {
            try {
                val intent = Intent(
                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION
                ).apply { data = Uri.parse("package:$packageName") }
                allFilesLauncher.launch(intent)
                return
            } catch (_: Exception) {
                // No such settings page on this device — fall through.
            }
        }
        ensureStorageReady()
    }

    /** Create the "Zeno Player" folders + the daily database backup
     *  (IO thread — the backup copies the database file). */
    private fun ensureStorageReady() {
        lifecycleScope.launch(Dispatchers.IO) {
            DeviceStorage.ensureFolders(this@MainActivity)
            DeviceStorage.backupIfDue(this@MainActivity)
        }
    }

    private fun buildChips() {
        val labels = listOf("Tous", "Vidéos", "Films", "Séries", "Chaînes")
        chipsRow.removeAllViews()
        for (label in labels) {
            val chip = LayoutInflater.from(this)
                .inflate(R.layout.item_chip, chipsRow, false) as TextView
            chip.text = label
            chip.setOnClickListener {
                currentChip = label
                buildChips()
                applyFilter()
            }
            chip.setBackgroundResource(
                if (label == currentChip) R.drawable.bg_chip_selected
                else R.drawable.bg_chip
            )
            chip.setTextColor(
                if (label == currentChip) getColor(R.color.black)
                else getColor(R.color.text_primary)
            )
            chipsRow.addView(chip)
        }
    }

    private fun switchTab(tab: Tab) {
        currentTab = tab
        // Tint the active tab gold, others secondary.
        val tabs = mapOf(
            Tab.LIBRARY to R.id.tabLibrary,
            Tab.TV to R.id.tabTv,
            Tab.EXPLORER to R.id.tabExplorer,
            Tab.FAVORITES to R.id.tabFavorites
        )
        for ((t, id) in tabs) {
            val view = findViewById<LinearLayout>(id)
            val icon = view.getChildAt(0) as ImageView
            val label = view.getChildAt(1) as TextView
            val active = t == tab
            icon.setColorFilter(
                getColor(if (active) R.color.gold else R.color.text_secondary)
            )
            label.setTextColor(
                getColor(if (active) R.color.gold else R.color.text_secondary)
            )
        }
        if (tab == Tab.TV) {
            startActivity(Intent(this, ContentListActivity::class.java).apply {
                putExtra(ContentListActivity.EXTRA_KIND, ContentListActivity.KIND_HUB)
            })
            return
        }
        if (tab == Tab.EXPLORER) {
            startActivity(Intent(this, ContentListActivity::class.java).apply {
                putExtra(ContentListActivity.EXTRA_KIND, ContentListActivity.KIND_EXPLORER)
            })
            return
        }
        applyFilter()
    }

    private fun loadLibrary() {
        lifecycleScope.launch {
            // Device videos (MediaStore) are merged with list content.
            // v1.0.1: never let a scan failure kill the launch — an
            // empty device list degrades to an empty library.
            val device = try {
                MediaStoreRepository.scanDeviceVideos(this@MainActivity)
            } catch (_: Exception) {
                emptyList()
            }
            // H14: paged load (5000 rows at a time) instead of one
            // unbounded dao.all() — the same pattern that OOM'd
            // Zeno TV on a 150k list. Rows stream into the list;
            // the UI updates per page.
            val stored = mutableListOf<LibraryItemEntity>()
            withContext(Dispatchers.IO) {
                var offset = 0
                while (true) {
                    val page = dao.paged(5000, offset)
                    if (page.isEmpty()) break
                    stored += page
                    offset += page.size
                    if (page.size < 5000) break
                }
            }
            val byId = stored.associateBy { it.id }
            val merged = (device + stored.filter { it.sourceId != null })
                .map { item ->
                    val saved = byId[item.id]
                    if (saved != null) item.copy(
                        resumePositionMs = saved.resumePositionMs,
                        favorite = saved.favorite,
                        watched = saved.watched
                    ) else item
                }
            allItems = merged
            // P12: the first load is done — only now may the UI
            // call the list "empty".
            libraryLoaded = true
            // Hero Reprendre: the most recently watched item with a position.
            resumeItem = merged
                .filter { it.resumePositionMs > 0 && it.durationMs > 0 }
                .maxByOrNull { it.updatedAt }
            resumeItem?.let {
                resumeCard.visibility = View.VISIBLE
                resumeTitle.text = it.title
                resumeProgress.progress =
                    ((it.resumePositionMs * 100) / it.durationMs).toInt()
            } ?: run { resumeCard.visibility = View.GONE }
            applyFilter()
        }
    }

    private fun applyFilter() {
        var list = allItems
        if (currentTab == Tab.FAVORITES) list = list.filter { it.favorite }
        list = when (currentChip) {
            "Vidéos" -> list.filter { it.kind == ContentKind.VIDEO.name }
            "Films" -> list.filter { it.kind == ContentKind.FILM.name }
            "Séries" -> list.filter {
                it.kind == ContentKind.SERIES.name || it.kind == ContentKind.EPISODE.name
            }
            "Chaînes" -> list.filter { it.kind == ContentKind.CHANNEL.name }
            else -> list
        }
        if (query.isNotBlank()) {
            list = list.filter {
                it.title.contains(query, ignoreCase = true) ||
                    (it.category?.contains(query, ignoreCase = true) == true)
            }
        }
        posterAdapter.submit(list)
        // P12: no false "empty" while the library is still loading.
        val showEmpty = libraryLoaded && list.isEmpty()
        emptyText.visibility = if (showEmpty) View.VISIBLE else View.GONE
        grid.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun openItem(item: LibraryItemEntity) {
        // C-5: mimeType + headers are filled by the factory (never
        // emptyMap() anymore).
        val source = com.zenoplayer.app.player.PlaySourceFactory.fromLibraryItem(item)
        ZenoPlayerApp.controller.play(
            source,
            startPositionMs = if (Prefs.autoResume) item.resumePositionMs else 0L
        )
        startActivity(Intent(this, PlayerActivity::class.java).apply {
            putExtra(PlayerActivity.EXTRA_ITEM_ID, item.id)
            putExtra(PlayerActivity.EXTRA_TITLE, item.title)
            putExtra(PlayerActivity.EXTRA_URI, item.uri)
            putExtra(PlayerActivity.EXTRA_IS_LIVE, source.isLive)
            putExtra(PlayerActivity.EXTRA_SERIES_ID, item.seriesId ?: "")
        })
    }

    // ------------------------------------------------------------------
    // Add a list / open a stream
    // ------------------------------------------------------------------

    private fun showAddDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_add_list, null)
        val spinner = view.findViewById<Spinner>(R.id.spinnerType)
        val nameField = view.findViewById<EditText>(R.id.editName)
        val urlField = view.findViewById<EditText>(R.id.editUrl)
        val macField = view.findViewById<EditText>(R.id.editMac)
        val pickFileBtn = view.findViewById<Button>(R.id.btnPickFile)
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.add_list_title)
            .setView(view)
            .setPositiveButton(R.string.add) { _, _ ->
                val type = spinner.selectedItemPosition
                val name = nameField.text.toString().ifBlank { "Liste" }
                when (type) {
                    0 -> addM3uUrl(name, urlField.text.toString())
                    1 -> pickM3uLauncher.launch("*/*")
                    2 -> openStreamUrl(urlField.text.toString())
                    3 -> addStalker(name, urlField.text.toString(), macField.text.toString())
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .create()
        pickFileBtn.setOnClickListener {
            dialog.dismiss()
            pickM3uLauncher.launch("*/*")
        }
        dialog.show()
    }

    private fun addM3uUrl(name: String, url: String) {
        if (url.isBlank()) {
            Toast.makeText(this, R.string.list_add_failed, Toast.LENGTH_SHORT).show()
            return
        }
        // P-007: no peek here — the import itself detects a single
        // HLS media playlist during discovery and collapses it to
        // one channel. Any http(s) URL may be a playlist; only the
        // fetched content decides.
        lifecycleScope.launch {
            // P1: adding a URL that is already imported
            // re-imports INTO the same source (same id, stable
            // item ids) instead of creating a duplicate source.
            val existingId = try {
                withContext(Dispatchers.IO) { dao.sourceByUrl(url)?.id }
            } catch (_: Exception) {
                null
            }
            importWithProgress { onProgress ->
                SourceImporter.importM3uUrl(
                    this@MainActivity, name, url, dao, db,
                    existingId, onProgress
                )
            }
        }
    }

    private fun importLocalM3u(uri: Uri) {
        // P1: same file re-imports into the same source, when the
        // stored URI still matches.
        lifecycleScope.launch {
            val existingId = try {
                withContext(Dispatchers.IO) {
                    dao.sourceByUrl(uri.toString())?.id
                }
            } catch (_: Exception) {
                null
            }
            importWithProgress { onProgress ->
                SourceImporter.importLocalM3u(
                    this@MainActivity, uri, dao, db, existingId, onProgress
                )
            }
        }
    }

    /**
     * Import with a progress dialog — the complete-load rule:
     * discovery counts first, then every entry, then verification
     * that loaded totals exactly match the discovered counts.
     */
    private fun importWithProgress(
        block: suspend ((SourceImporter.ImportProgress) -> Unit) -> Unit
    ) {
        val density = resources.displayMetrics.density
        val pad = (16 * density).toInt()
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        val progressBar = ProgressBar(
            this, null, android.R.attr.progressBarStyleHorizontal
        ).apply { isIndeterminate = true; max = 100 }
        val statusText = TextView(this).apply {
            text = getString(R.string.import_discovering, 0)
            setPadding(0, (12 * density).toInt(), 0, 0)
        }
        layout.addView(
            progressBar,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        layout.addView(
            statusText,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.import_title)
            .setView(layout)
            .setCancelable(false)
            .create()
        dialog.show()

        val onProgress: (SourceImporter.ImportProgress) -> Unit = { p ->
            runOnUiThread {
                when (p) {
                    // P-069: download progress (KB downloaded, total
                    // when the server sends it — determinate then).
                    is SourceImporter.ImportProgress.Downloading -> {
                        val total = p.total
                        if (total != null && total > 0) {
                            progressBar.isIndeterminate = false
                            progressBar.max = 100
                            progressBar.progress =
                                ((p.bytes * 100) / total).toInt().coerceIn(0, 100)
                        } else {
                            progressBar.isIndeterminate = true
                        }
                        statusText.text = getString(
                            R.string.import_downloading,
                            p.bytes / 1024
                        )
                    }
                    is SourceImporter.ImportProgress.Discovering -> {
                        progressBar.isIndeterminate = true
                        statusText.text =
                            getString(R.string.import_discovering, p.scanned)
                    }
                    is SourceImporter.ImportProgress.Discovered -> {
                        progressBar.isIndeterminate = true
                        statusText.text = getString(
                            R.string.import_discovered,
                            p.counts.channels, p.counts.films, p.counts.series
                        )
                    }
                    is SourceImporter.ImportProgress.Loading -> {
                        progressBar.isIndeterminate = false
                        progressBar.max = p.total.coerceAtLeast(1)
                        progressBar.progress = p.loaded
                        statusText.text =
                            getString(R.string.import_loading, p.loaded, p.total)
                    }
                    is SourceImporter.ImportProgress.EpgLoading -> {
                        progressBar.isIndeterminate = true
                        statusText.text =
                            getString(R.string.import_epg_loading, p.loaded)
                    }
                    is SourceImporter.ImportProgress.Done -> {
                        dialog.dismiss()
                        val summary = getString(
                            R.string.import_done,
                            p.loaded.channels, p.loaded.films,
                            p.loaded.series, p.loaded.epgPrograms
                        )
                        val extra = buildString {
                            // P-067: a 304 ends the import as
                            // "unchanged" — nothing was rewritten.
                            if (p.unchanged) append("\n").append(
                                getString(R.string.import_unchanged)
                            )
                            if (!p.exactMatch) append("\n").append(
                                getString(
                                    R.string.import_mismatch,
                                    p.counts.total, p.loaded.total
                                )
                            )
                            if (p.malformed > 0) append("\n").append(
                                getString(R.string.import_malformed, p.malformed)
                            )
                        }
                        AlertDialog.Builder(this)
                            .setTitle(R.string.import_title)
                            .setMessage(summary + extra)
                            .setPositiveButton(R.string.ok, null)
                            .show()
                        loadLibrary()
                    }
                    is SourceImporter.ImportProgress.Failed -> {
                        dialog.dismiss()
                        Toast.makeText(
                            this,
                            getString(R.string.import_failed, p.message),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
        lifecycleScope.launch { block(onProgress) }
    }

    private fun addStalker(name: String, portalUrl: String, mac: String) {
        if (portalUrl.isBlank() || mac.isBlank()) {
            Toast.makeText(this, R.string.list_add_failed, Toast.LENGTH_SHORT).show()
            return
        }
        // P1: same portal + same MAC re-imports into the same source.
        lifecycleScope.launch {
            val existingId = try {
                withContext(Dispatchers.IO) {
                    dao.sourceByPortal(portalUrl, mac)?.id
                }
            } catch (_: Exception) {
                null
            }
            importWithProgress { onProgress ->
                SourceImporter.importStalker(
                    name, portalUrl, mac, dao, db, existingId, onProgress
                )
            }
        }
    }

    private fun openStreamUrl(url: String) {
        if (url.isBlank()) {
            Toast.makeText(this, R.string.list_add_failed, Toast.LENGTH_SHORT).show()
            return
        }
        // C-5/C-9: mimeType + headers from the factory; isLive is
        // computed from the MIME / extension AFTER stripping the
        // query string (`?token=` used to break the .m3u8 test).
        // A VLC-style `|` header suffix is split out, not played.
        val source = com.zenoplayer.app.player.PlaySourceFactory.fromUrl(url)
        ZenoPlayerApp.controller.play(source)
        startActivity(Intent(this, PlayerActivity::class.java).apply {
            putExtra(PlayerActivity.EXTRA_ITEM_ID, source.id)
            putExtra(PlayerActivity.EXTRA_TITLE, source.title)
            putExtra(PlayerActivity.EXTRA_URI, source.uri)
            putExtra(PlayerActivity.EXTRA_IS_LIVE, source.isLive)
        })
    }
}
