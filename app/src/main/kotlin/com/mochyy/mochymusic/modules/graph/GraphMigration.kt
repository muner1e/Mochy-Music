// the first app graph, built from the settings people already had, so nothing they set changes until they edit the graph

package com.mochyy.mochymusic.modules.graph

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import com.mochyy.mochymusic.constants.CanvasOrder
import com.mochyy.mochymusic.constants.CanvasOrderKey
import com.mochyy.mochymusic.constants.CanvasSource
import com.mochyy.mochymusic.constants.CanvasSourcesKey
import com.mochyy.mochymusic.constants.PreferredShareLinkSourceKey
import com.mochyy.mochymusic.constants.YtmSyncKey
import com.mochyy.mochymusic.module.ServiceIds
import com.mochyy.mochymusic.utils.dataStore
import kotlinx.coroutines.flow.first

object GraphMigration {

    suspend fun build(context: Context, installed: Map<Slot, Set<String>>): AppGraph {
        val prefs = context.dataStore.data.first()
        fun present(slot: Slot) = installed[slot].orEmpty()
        fun catalogIn(slot: Slot) = listOf(SlotItems.Catalog).filter { it in present(slot) }

        // Spotify is the primary provider for Home, Search, Queue, Share, Sync, Import and Accounts; catalog stays behind as fallback
        fun spotifyFirst(slot: Slot, extra: List<String> = emptyList()): List<String> {
            val available = present(slot)
            val ordered = buildList {
                if (ServiceIds.SPOTIFY in available) add(ServiceIds.SPOTIFY)
                addAll(catalogIn(slot))
                addAll(extra)
                addAll(available)
            }
            return ordered.distinct()
        }

        var graph = GraphRules.everything()
        graph = graph.withStack(Slot.Search, spotifyFirst(Slot.Search))
        graph = graph.withStack(Slot.Home, spotifyFirst(Slot.Home))
        graph = graph.withStack(Slot.Queue, spotifyFirst(Slot.Queue, listOf(SlotItems.Local)))
        graph = graph.withStack(Slot.Share, shareStack(prefs, ServiceIds.SPOTIFY, present(Slot.Share)))
        graph = graph.withStack(Slot.Sync, spotifyFirst(Slot.Sync).filter { it == ServiceIds.SPOTIFY || syncsToday(prefs, it) })
        for (slot in listOf(Slot.Info, Slot.Covers, Slot.Accounts, Slot.Import, Slot.Fx)) {
            graph = graph.withStack(slot, spotifyFirst(slot))
        }
        // everything installed now has had its chance, so an update doesn't push old modules into new places
        for (slot in Slot.entries.filter { it.ownedByGraph }) graph = graph.withSeen(slot, present(slot))
        migrateCanvasOrder(context, prefs)
        return graph.copy(template = GraphTemplates.CustomId)
    }

    private fun shareStack(prefs: Preferences, replacing: String?, present: Set<String>): List<String> {
        val chosen = when (prefs[PreferredShareLinkSourceKey]) {
            "youtube" -> SlotItems.Catalog
            else -> ServiceIds.SPOTIFY
        }
        return listOf(chosen, SlotItems.Catalog).filter { it in present || it == SlotItems.Catalog }.distinct()
    }

    // each service's auto sync switch: Spotify on by default, YouTube off unless explicitly enabled
    private fun syncsToday(prefs: Preferences, id: String): Boolean = when (id) {
        SlotItems.Catalog -> prefs[YtmSyncKey] ?: false
        ServiceIds.SPOTIFY -> true
        else -> true
    }

    // the six fixed orders become one list people can drag
    private suspend fun migrateCanvasOrder(context: Context, prefs: Preferences) {
        if (prefs[CanvasSourcesKey] != null) return
        val order = prefs[CanvasOrderKey]?.let { name -> CanvasOrder.entries.firstOrNull { it.name == name } } ?: CanvasOrder.APPLE_TIDAL_SPOTIFY
        val list = order.sources.map(::canvasKeyOf)
        context.dataStore.edit { it[CanvasSourcesKey] = list.joinToString(",") }
    }

    fun canvasKeyOf(source: CanvasSource): String = when (source) {
        CanvasSource.APPLE_MUSIC -> SlotItems.CanvasApple
        CanvasSource.TIDAL -> SlotItems.CanvasTidal
        CanvasSource.SPOTIFY -> SlotItems.CanvasSpotify
    }
}
