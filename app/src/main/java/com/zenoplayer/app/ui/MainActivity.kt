package com.zenoplayer.app.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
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
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.zenoplayer.app.FullScreenActivity
import com.zenoplayer.app.Prefs
import com.zenoplayer.app.R
import com.zenoplayer.app.ZenoPlayerApp
import com.zenoplayer.app.data.AppDatabase
import com.zenoplayer.app.data.ContentKind
import com.zenoplayer.app.data.LibraryItemEntity
import com.zenoplayer.app.data.M3uParser
import com.zenoplayer.app.data.MediaStoreRepository
import com.zenoplayer.app.data.PlaylistSourceEntity
import com.zenoplayer.app.data.StalkerClient
import com.zenoplayer.app.player.PlaySource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.UUID
import java.util.concurrent.TimeUnit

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

    /** Double-Back exit (root screen only): first Back shows a toast
     *  within a 2-second window; the second Back opens the exit
     *  confirmation. Back inside the app navigates normally. */
    private var lastBackPress = 0L

    private val posterAdapter = LibraryAdapter { item -> openItem(item) }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { loadLibrary() }

    private val pickM3uLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        uri?.let { importLocalM3u(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        dao = AppDatabase.get(this).libraryDao()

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

    private fun requestPermissionsIfNeeded() {
        val perms = if (Build.VERSION.SDK_INT >= 33) {
            arrayOf(Manifest.permission.READ_MEDIA_VIDEO)
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) !=
                PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) permissionLauncher.launch(missing.toTypedArray())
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
            val device = MediaStoreRepository.scanDeviceVideos(this@MainActivity)
            val stored = withContext(Dispatchers.IO) { dao.all() }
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
        emptyText.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        grid.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun openItem(item: LibraryItemEntity) {
        val source = PlaySource(
            id = item.id,
            uri = item.uri,
            title = item.title,
            isLive = item.kind == ContentKind.CHANNEL.name,
            seriesId = item.seriesId,
            season = item.season,
            episodeIndex = item.episode ?: -1
        )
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
        lifecycleScope.launch {
            val text = withContext(Dispatchers.IO) {
                try {
                    val client = OkHttpClient.Builder()
                        .connectTimeout(15, TimeUnit.SECONDS)
                        .readTimeout(30, TimeUnit.SECONDS).build()
                    val req = Request.Builder().url(url).build()
                    client.newCall(req).execute().use { resp ->
                        if (resp.isSuccessful) resp.body?.string() else null
                    }
                } catch (_: Exception) {
                    null
                }
            }
            if (text == null) {
                Toast.makeText(this@MainActivity, R.string.list_add_failed, Toast.LENGTH_SHORT).show()
                return@launch
            }
            importM3uText(name, text, kind = "M3U_URL", url = url)
        }
    }

    private fun importLocalM3u(uri: Uri) {
        lifecycleScope.launch {
            val text = withContext(Dispatchers.IO) {
                contentResolver.openInputStream(uri)?.bufferedReader()?.readText()
            }
            if (text == null) {
                Toast.makeText(this@MainActivity, R.string.list_add_failed, Toast.LENGTH_SHORT).show()
                return@launch
            }
            importM3uText("Fichier local", text, kind = "M3U_FILE", url = uri.toString())
        }
    }

    private suspend fun importM3uText(name: String, text: String, kind: String, url: String) {
        val entries = M3uParser.parse(text)
        val cls = M3uParser.classify(entries)
        val sourceId = UUID.randomUUID().toString()
        val source = PlaylistSourceEntity(
            id = sourceId, name = name, kind = kind, url = url,
            mac = null, username = null, password = null
        )
        val entities = entries.map { e ->
            LibraryItemEntity(
                id = "src-$sourceId-${e.url.hashCode()}",
                title = e.title,
                kind = e.kind.name,
                uri = e.url,
                category = e.group,
                posterUrl = e.logo,
                posterPath = null,
                durationMs = 0L,
                year = null,
                synopsis = null,
                sourceId = sourceId,
                seriesId = if (e.kind == ContentKind.SERIES) e.title else null,
                season = null,
                episode = null
            )
        }
        withContext(Dispatchers.IO) {
            dao.upsertSource(source)
            dao.upsertAll(entities)
        }
        Toast.makeText(
            this,
            getString(
                R.string.list_added,
                cls.channels.size, cls.films.size, cls.series.size
            ),
            Toast.LENGTH_LONG
        ).show()
        loadLibrary()
    }

    private fun addStalker(name: String, portalUrl: String, mac: String) {
        if (portalUrl.isBlank() || mac.isBlank()) {
            Toast.makeText(this, R.string.list_add_failed, Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch {
            val token = StalkerClient.handshake(portalUrl, mac)
            if (token == null) {
                Toast.makeText(this@MainActivity, R.string.list_add_failed, Toast.LENGTH_SHORT).show()
                return@launch
            }
            val channels = StalkerClient.channels(portalUrl, mac, token)
            val sourceId = UUID.randomUUID().toString()
            val source = PlaylistSourceEntity(
                id = sourceId, name = name, kind = "STALKER", url = portalUrl,
                mac = mac, username = null, password = null
            )
            val entities = channels.map { c ->
                LibraryItemEntity(
                    id = "src-$sourceId-${c.id}",
                    title = c.name,
                    kind = ContentKind.CHANNEL.name,
                    uri = c.url,
                    category = c.category,
                    posterUrl = c.logo,
                    posterPath = null,
                    durationMs = 0L,
                    year = null,
                    synopsis = null,
                    sourceId = sourceId,
                    seriesId = null,
                    season = null,
                    episode = null
                )
            }
            withContext(Dispatchers.IO) {
                dao.upsertSource(source)
                dao.upsertAll(entities)
            }
            Toast.makeText(
                this@MainActivity,
                getString(R.string.list_added, channels.size, 0, 0),
                Toast.LENGTH_LONG
            ).show()
            loadLibrary()
        }
    }

    private fun openStreamUrl(url: String) {
        if (url.isBlank()) {
            Toast.makeText(this, R.string.list_add_failed, Toast.LENGTH_SHORT).show()
            return
        }
        val source = PlaySource(
            id = "stream-${url.hashCode()}",
            uri = url,
            title = url,
            isLive = url.endsWith(".m3u8", ignoreCase = true)
        )
        ZenoPlayerApp.controller.play(source)
        startActivity(Intent(this, PlayerActivity::class.java).apply {
            putExtra(PlayerActivity.EXTRA_ITEM_ID, source.id)
            putExtra(PlayerActivity.EXTRA_TITLE, source.title)
            putExtra(PlayerActivity.EXTRA_URI, source.uri)
            putExtra(PlayerActivity.EXTRA_IS_LIVE, source.isLive)
        })
    }
}
