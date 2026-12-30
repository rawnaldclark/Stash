package com.stash.feature.library.mixbuilder

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.stash.core.ui.components.record.PlainGroove
import com.stash.core.ui.components.record.grooveBands
import com.stash.core.ui.components.record.rememberCoverTones
import com.stash.core.ui.components.record.rememberSongTones
import com.stash.core.ui.components.record.shade
import com.stash.feature.library.record.Chip
import com.stash.feature.library.record.Cta
import com.stash.feature.library.record.Ink
import com.stash.feature.library.record.LARGE_TEXT
import com.stash.feature.library.record.Paper
import com.stash.feature.library.record.RecordPlace
import com.stash.feature.library.record.Soft
import com.stash.feature.library.record.SongLine
import com.stash.feature.library.record.paper
import com.stash.feature.library.record.placeFor
import com.stash.feature.library.record.question
import com.stash.feature.library.record.small
import com.stash.feature.library.record.textScale

/** Where the record stands once the mix is made: whole, in the middle of the upper half. */
internal fun madePlace(width: Dp, height: Dp, empty: Boolean = false): RecordPlace {
    // Before its first songs there is only the record and its name, so they stand in the middle; then they make room for the songs.
    val words = (height * if (empty) .62f else .46f).coerceIn(230.dp, if (empty) 560.dp else 430.dp)
    val across = minOf(words - 34.dp, width * .86f)
    val size = placeFor(width, height, 0.dp).size
    return RecordPlace(size = size, center = words / 2 + 12.dp, scale = across / size, words = words)
}

/**
 * The made mix's grooves, null before there is one: the listener's own songs it started with side by side by color, then each song
 * in the order it came, then a dark one for each still to be found.
 */
@Composable
internal fun rememberMadeGrooves(made: MadeMix?): List<Color?>? {
    val songs = made?.songs.orEmpty()
    val own = songs.takeWhile { !it.isNew }.map { it.cover }
    val since = songs.drop(own.size).map { it.cover }
    val ownCovers = remember(own) { own.filterNotNull().distinct() }
    val tones = rememberCoverTones(ownCovers)
    val sinceTones = rememberSongTones(since)
    if (made == null) return null
    val read = ownCovers.isEmpty() || tones.isNotEmpty()
    return remember(own, tones, sinceTones, made.size) {
        val mine: List<Color?> = if (read) grooveBands(own.map { it?.let(tones::get) ?: PlainGroove }, own.size) else List(own.size) { null }
        val later = sinceTones.mapIndexed { i, c -> c?.let { shade(it, i) } }
        mine + later + List<Color?>((made.size - own.size - since.size).coerceAtLeast(0)) { null }
    }
}

/** What is said under the mix's name while it fills, and once it is whole. */
internal fun madeWords(made: MadeMix): String = when {
    made.songs.isEmpty() && made.done -> "Nothing fits all of that yet. Try fewer picks, or other years."
    made.songs.isEmpty() && made.waits -> "You're offline. Its songs come once you're back online."
    made.songs.isEmpty() -> "Finding its first songs"
    made.waits -> listOfNotNull(
        (if (made.songs.size == 1) "1 song" else "${made.songs.size} songs") + if (made.fresh == 0) " from your library" else "",
        "${made.fresh} new to you".takeIf { made.fresh > 0 }, (if (made.songs.size < made.length) "the rest" else "new ones") + " once you're online",
    ).joinToString(" · ")
    !made.ready -> (made.now?.let { "Playing $it · " }.orEmpty()) + "${made.songs.size} of ${made.size} songs in"
    else -> listOfNotNull(
        // Neither their library nor the search had more that fits: it says so, and the next refresh looks again.
        if (made.size < made.length) "All ${made.size} that fit, of ${made.length}" else if (made.size == 1) "1 song" else "${made.size} songs",
        "${made.fresh} new to you".takeIf { made.fresh > 0 }, "refreshes on its own",
    ).joinToString(" · ")
}

/** The mix just made, under its record: it plays already, unless something else does ([MixMaking]), and the songs found for it land on top of the list as they come. */
@Composable
internal fun MadeMixPage(made: MadeMix, words: Dp, list: LazyListState, actions: MixBuilderActions, onOpen: (Long) -> Unit, onShare: (Long) -> Unit) {
    val id = made.playlistId
    LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(horizontal = 16.dp)) {
        item(key = "head") {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                Spacer(Modifier.height(words))
                Text(made.name, style = question(32), color = Paper, textAlign = TextAlign.Center, maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.semantics { heading() })
                Text(
                    madeWords(made), style = small(), color = Soft, textAlign = TextAlign.Center, maxLines = 4, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 6.dp).heightIn(min = 20.dp).semantics { if (made.songs.isEmpty() || made.ready || made.waits) liveRegion = LiveRegionMode.Polite },
                )
                if (made.songs.isEmpty()) {
                    if (made.done || made.waits) Box(Modifier.padding(top = 22.dp).width(260.dp)) { Cta("Change the picks", onClick = actions::changeMade) }
                } else {
                    Row(Modifier.padding(top = 18.dp, bottom = 14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(pillGap())) {
                        Pill("Shuffle", onClick = actions::shuffleMade)
                        PlayButton(playing = made.playing, onClick = actions::playOrPause)
                        Pill("Share", enabled = id != null) { id?.let(onShare) }
                    }
                }
            }
        }
        items(made.songs.asReversed(), key = { it.id }) { song ->
            SongLine(song.title, song.artist, song.cover, Modifier.animateItem().clickable(role = Role.Button) { actions.playMade(song) }, isNew = song.isNew)
        }
        item(key = "foot") {
            Column(Modifier.fillMaxWidth().padding(top = 10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                if (id != null && made.songs.isNotEmpty()) Chip("Open the mix", onClick = { onOpen(id) })
                Spacer(Modifier.navigationBarsPadding().height(24.dp))
            }
        }
    }
}

/** The room round the play button; the pills beside it need more of the row with large text. */
@Composable
internal fun pillGap(): Dp = if (textScale() < LARGE_TEXT) 18.dp else 8.dp

/** A quiet pill beside the play button. */
@Composable
internal fun Pill(label: String, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        Modifier.heightIn(min = 48.dp).clip(CircleShape).background(paper(.15f)).clickable(enabled = enabled, role = Role.Button, onClick = onClick).padding(horizontal = if (textScale() < LARGE_TEXT) 20.dp else 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold), color = Paper, maxLines = 1)
    }
}

/** The one big white circle: play, or pause while it plays. */
@Composable
internal fun PlayButton(playing: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.size(68.dp).clip(CircleShape).background(Paper).clickable(role = Role.Button, onClick = onClick).semantics { contentDescription = if (playing) "Pause" else "Play" },
        contentAlignment = Alignment.Center,
    ) { Icon(if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow, null, tint = Ink, modifier = Modifier.size(34.dp)) }
}
