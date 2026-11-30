package com.zenoplayer.app.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.zenoplayer.app.ui.FullScreenActivity
import com.zenoplayer.app.R
import com.zenoplayer.app.ZenoPlayerApp
import com.zenoplayer.app.data.AppDatabase
import com.zenoplayer.app.data.ContentKind
import com.zenoplayer.app.data.LibraryItemEntity
import com.zenoplayer.app.data.MediaStoreRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Content lists (prototype §3 + decision 12:38): the Zeno TV hub
 * splits list content into THREE separate interfaces — Chaînes,
 * Films, Séries — plus the Explorer (device folders + LAN + open
 * stream). No demo content: the real app only shows the user's own
 * lists and videos.
 */
class ContentListActivity : FullScreenActivity() {

    companion object {
        const val EXTRA_KIND = "kind"
        const val KIND_HUB = "hub"
        const val KIND_CHANNELS = "channels"
        const val KIND_FILMS = "films"
        const val KIND_SERIES = "series"
        const val KIND_EXPLORER = "explorer"
    }

    private lateinit var dao: com.zenoplayer.app.data.LibraryDao
    private lateinit var list: RecyclerView
    private lateinit var emptyText: TextView
    private lateinit var titleView: TextView

    /**
     * P12 (Easy Xtream): "empty" is only shown AFTER the first
     * load of this screen completes — before that the list is
     * "loading", not empty. Each show*() sets it when its data
     * arrives; showEmpty() gates every emptyText update on it.
     */
    private var contentLoaded = false

    private fun showEmpty(isEmpty: Boolean) {
        emptyText.visibility =
            if (contentLoaded && isEmpty) View.VISIBLE else View.GONE
    }

    private val posterAdapter = LibraryAdapter { openItem(it) }
    private val channelAdapter = ChannelAdapter { openItem(it) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_content_list)
        dao = AppDatabase.get(this).libraryDao()

        list = findViewById(R.id.contentList)
        emptyText = findViewById(R.id.emptyText)
        titleView = findViewById(R.id.listTitle)
        findViewById<View>(R.id.btnBack).setOnClickListener { finish() }

        when (intent.getStringExtra(EXTRA_KIND) ?: KIND_HUB) {
            KIND_CHANNELS -> showChannels()
            KIND_FILMS -> showFilms()
            KIND_SERIES -> showSeries()
            KIND_EXPLORER -> showExplorer()
            else -> showHub()
        }
    }

    private fun showHub() {
        titleView.text = getString(R.string.tab_tv)
        list.layoutManager = LinearLayoutManager(this)
        lifecycleScope.launch {
            // H14: COUNT queries, not dao.all() — the hub only needs
            // counts, never the rows.
            val channels = withContext(Dispatchers.IO) {
                dao.countByKind(ContentKind.CHANNEL.name)
            }
            val films = withContext(Dispatchers.IO) {
                dao.countByKind(ContentKind.FILM.name)
            }
            val series = withContext(Dispatchers.IO) { dao.seriesIds().size }
            val sources = withContext(Dispatchers.IO) { dao.sources() }
            val rows = mutableListOf<LibraryItemEntity>()
            rows += LibraryItemEntity(
                id = "hub-channels", title = getString(R.string.channels),
                kind = "HUB", uri = "", category = "$channels chaîne(s)",
                posterUrl = null, posterPath = null, durationMs = 0,
                year = null, synopsis = null, sourceId = null,
                seriesId = null, season = null, episode = null
            )
            rows += LibraryItemEntity(
                id = "hub-films", title = getString(R.string.films),
                kind = "HUB", uri = "", category = "$films film(s)",
                posterUrl = null, posterPath = null, durationMs = 0,
                year = null, synopsis = null, sourceId = null,
                seriesId = null, season = null, episode = null
            )
            rows += LibraryItemEntity(
                id = "hub-series", title = getString(R.string.series),
                kind = "HUB", uri = "", category = "$series série(s)",
                posterUrl = null, posterPath = null, durationMs = 0,
                year = null, synopsis = null, sourceId = null,
                seriesId = null, season = null, episode = null
            )
            for (s in sources) {
                // Exact discovered counts from the last complete import.
                val counts = if (s.channelCount + s.filmCount + s.seriesCount > 0) {
                    "${s.channelCount} ch · ${s.filmCount} f · ${s.seriesCount} s"
                } else {
                    s.kind
                }
                rows += LibraryItemEntity(
                    id = "hub-src-${s.id}", title = s.name,
                    kind = "HUB", uri = "", category = counts,
                    posterUrl = null, posterPath = null, durationMs = 0,
                    year = null, synopsis = null, sourceId = null,
                    seriesId = null, season = null, episode = null
                )
            }
            list.adapter = channelAdapter
            channelAdapter.submit(rows)
            contentLoaded = true
            showEmpty(rows.isEmpty())
        }
    }

    private fun showChannels() {
        titleView.text = getString(R.string.channels)
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = channelAdapter
        lifecycleScope.launch {
            val items = withContext(Dispatchers.IO) {
                dao.byKind(ContentKind.CHANNEL.name)
            }
            channelAdapter.submit(items)
            contentLoaded = true
            showEmpty(items.isEmpty())
        }
    }

    private fun showFilms() {
        titleView.text = getString(R.string.films)
        list.layoutManager = GridLayoutManager(this, 3)
        list.adapter = posterAdapter
        lifecycleScope.launch {
            val items = withContext(Dispatchers.IO) {
                dao.byKind(ContentKind.FILM.name)
            }
            posterAdapter.submit(items)
            contentLoaded = true
            showEmpty(items.isEmpty())
        }
    }

    private fun showSeries() {
        titleView.text = getString(R.string.series)
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = channelAdapter
        lifecycleScope.launch {
            // H14: targeted kind queries, not dao.all().
            val items = withContext(Dispatchers.IO) {
                dao.byKind(ContentKind.SERIES.name) +
                    dao.byKind(ContentKind.EPISODE.name)
            }
            val series = items.filter {
                it.kind == ContentKind.SERIES.name || it.kind == ContentKind.EPISODE.name
            }.groupBy { it.seriesId ?: it.title }
                .map { (key, eps) ->
                    LibraryItemEntity(
                        id = "series-$key", title = key,
                        kind = ContentKind.SERIES.name, uri = eps.first().uri,
                        category = "${eps.size} épisode(s)",
                        posterUrl = eps.first().posterUrl, posterPath = null,
                        durationMs = 0, year = null, synopsis = null,
                        sourceId = null, seriesId = key,
                        season = null, episode = null
                    )
                }
            channelAdapter.submit(series)
            contentLoaded = true
            showEmpty(series.isEmpty())
        }
    }

    private fun showExplorer() {
        titleView.text = getString(R.string.tab_explorer)
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = channelAdapter
        lifecycleScope.launch {
            val videos = MediaStoreRepository.scanDeviceVideos(this@ContentListActivity)
            val buckets = videos.groupBy { it.category ?: "Vidéos" }
                .map { (bucket, items) ->
                    LibraryItemEntity(
                        id = "bucket-$bucket", title = bucket,
                        kind = "FOLDER", uri = items.first().uri,
                        category = "${items.size} vidéo(s)",
                        posterUrl = null, posterPath = null, durationMs = 0,
                        year = null, synopsis = null, sourceId = null,
                        seriesId = null, season = null, episode = null
                    )
                }
            val rows = buckets + listOf(
                LibraryItemEntity(
                    id = "explorer-lan", title = getString(R.string.lan_browse),
                    kind = "LAN", uri = "", category = "SMB · FTP · WebDAV · UPnP",
                    posterUrl = null, posterPath = null, durationMs = 0,
                    year = null, synopsis = null, sourceId = null,
                    seriesId = null, season = null, episode = null
                ),
                LibraryItemEntity(
                    id = "explorer-stream", title = getString(R.string.open_stream),
                    kind = "STREAM", uri = "", category = "",
                    posterUrl = null, posterPath = null, durationMs = 0,
                    year = null, synopsis = null, sourceId = null,
                    seriesId = null, season = null, episode = null
                )
            )
            channelAdapter.submit(rows)
            contentLoaded = true
            showEmpty(rows.isEmpty())
        }
    }

    private fun openItem(item: LibraryItemEntity) {
        when (item.id) {
            "hub-channels" -> {
                startActivity(Intent(this, ContentListActivity::class.java).apply {
                    putExtra(EXTRA_KIND, KIND_CHANNELS)
                })
                return
            }
            "hub-films" -> {
                startActivity(Intent(this, ContentListActivity::class.java).apply {
                    putExtra(EXTRA_KIND, KIND_FILMS)
                })
                return
            }
            "hub-series" -> {
                startActivity(Intent(this, ContentListActivity::class.java).apply {
                    putExtra(EXTRA_KIND, KIND_SERIES)
                })
                return
            }
            "explorer-lan" -> {
                Toast.makeText(this, R.string.lan_coming, Toast.LENGTH_SHORT).show()
                return
            }
            "explorer-stream" -> {
                Toast.makeText(this, R.string.open_stream_hint, Toast.LENGTH_SHORT).show()
                return
            }
        }
        if (item.kind == ContentKind.SERIES.name && item.id.startsWith("series-")) {
            // Open the episodes of this series.
            lifecycleScope.launch {
                val eps = withContext(Dispatchers.IO) {
                    dao.bySeries(item.seriesId ?: item.id.removePrefix("series-"))
                }
                if (eps.isNotEmpty()) openItem(eps.first())
            }
            return
        }
        if (item.uri.isBlank()) return
        // C-5: mimeType + headers are filled by the factory (never
        // emptyMap() anymore).
        val source = com.zenoplayer.app.player.PlaySourceFactory.fromLibraryItem(item)
        ZenoPlayerApp.controller.play(source)
        // P-038: zap preconnect — warm the sockets of the adjacent
        // channels in this list, so the next zap starts warm.
        if (item.kind == ContentKind.CHANNEL.name) {
            lifecycleScope.launch {
                val channels = withContext(Dispatchers.IO) {
                    dao.byKind(ContentKind.CHANNEL.name)
                }
                val idx = channels.indexOfFirst { it.id == item.id }
                if (idx >= 0) {
                    val neighbours = listOfNotNull(
                        channels.getOrNull(idx - 1)?.uri,
                        channels.getOrNull(idx + 1)?.uri
                    )
                    if (neighbours.isNotEmpty()) {
                        ZenoPlayerApp.controller.prefetchNeighbors(neighbours)
                    }
                }
            }
        }
        startActivity(Intent(this, PlayerActivity::class.java).apply {
            putExtra(PlayerActivity.EXTRA_ITEM_ID, item.id)
            putExtra(PlayerActivity.EXTRA_TITLE, item.title)
            putExtra(PlayerActivity.EXTRA_URI, item.uri)
            putExtra(PlayerActivity.EXTRA_IS_LIVE, source.isLive)
            putExtra(PlayerActivity.EXTRA_SERIES_ID, item.seriesId ?: "")
        })
    }
}
