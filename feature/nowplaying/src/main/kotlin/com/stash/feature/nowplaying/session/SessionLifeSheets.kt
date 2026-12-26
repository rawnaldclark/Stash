package com.stash.feature.nowplaying.session

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.stash.core.model.listen.SongStats
import com.stash.feature.nowplaying.R
import com.stash.feature.nowplaying.listen.eventText

/*
 * The room's life, drawn: a feed line's words and a song's crowd line. The React tray that used to live here is
 * gone with the pull-up room: the faces are a strip on the room itself and the phrases a row in it
 * (SessionRoomPanel), so neither covers the feed.
 */

/**
 * One feed line's words. [text] is what the room shows, with [name] (the person it is about, when it starts the
 * line) in bold; [spoken] is what a screen reader says: the same, but a face by its name ("shrug"), never its
 * characters.
 */
internal class FeedWords(val text: String, val name: String?, val spoken: String) {
    /** A line of plain words: said as it is shown. */
    constructor(text: String, name: String?) : this(text, name, spoken = text)

    /** [text] with [name] in bold where the line leads with it. Found in the finished sentence, so any language's word order works. */
    fun styled(): AnnotatedString = buildAnnotatedString {
        append(text)
        if (!name.isNullOrEmpty() && text.startsWith(name)) addStyle(SpanStyle(fontWeight = FontWeight.SemiBold), 0, name.length)
    }
}

/** [line] as words, or null for one this app can't word (a newer app's phrase or face). */
@Composable
internal fun feedWords(line: FeedLine): FeedWords? {
    val someone = stringResource(R.string.listen_someone)
    return when (line) {
        is FeedLine.Joined -> (line.name ?: someone).let { who -> FeedWords(stringResource(R.string.life_joined, who), who) }
        is FeedLine.Said -> phraseRes(line.phrase)?.let { words ->
            val who = line.name ?: someone
            // Folded: "Tune! ×4", whoever said it.
            if (line.count > 1) FeedWords(stringResource(R.string.life_said_many, stringResource(words), line.count), null)
            else FeedWords(stringResource(R.string.life_said, who, stringResource(words)), who)
        }
        is FeedLine.Reacted -> faceText(line.face)?.let { face ->
            val who = line.name ?: someone
            val named = faceSpoken(line.face)
            if (line.count > 1) {
                FeedWords(
                    text = stringResource(R.string.life_reacted_many, who, face, line.count),
                    name = who,
                    spoken = stringResource(R.string.life_reacted_many_spoken, who, named, line.count),
                )
            } else {
                FeedWords(stringResource(R.string.life_reacted, who, face), who, stringResource(R.string.life_reacted_spoken, who, named))
            }
        }
        is FeedLine.Favourite -> FeedWords(stringResource(R.string.life_favourite_line, line.title), null)
        is FeedLine.Back -> (line.name ?: someone).let { who -> FeedWords(stringResource(R.string.life_back, who), who) }
        is FeedLine.Did -> FeedWords(eventText(line.event, line.event.memberId.takeIf { line.mine }, LocalContext.current.resources), line.event.name ?: someone)
        FeedLine.LastSong -> FeedWords(stringResource(R.string.life_last_song), null)
        is FeedLine.OffDecks -> (line.name ?: someone).let { who -> FeedWords(stringResource(R.string.decks_feed_off, who), who) }
    }
}

/** About the playing song: "Crowd favourite" once it is one, and how many saved it. Nothing until there's something to say. */
@Composable
internal fun SongCrowdLine(stats: SongStats?, accent: Color, muted: Color, modifier: Modifier = Modifier) {
    if (stats == null || (!stats.favourite && stats.saves == 0)) return
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (stats.favourite) {
            Row(
                Modifier.clip(CircleShape).border(1.dp, accent.copy(alpha = 0.5f), CircleShape).padding(horizontal = 10.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(Icons.Rounded.Star, contentDescription = null, tint = accent, modifier = Modifier.size(14.dp).clearAndSetSemantics { })
                Text(
                    stringResource(R.string.life_favourite),
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = accent,
                )
            }
        }
        if (stats.saves > 0) {
            Text(
                pluralStringResource(R.plurals.life_saved, stats.saves, stats.saves),
                style = MaterialTheme.typography.labelMedium,
                color = muted,
            )
        }
    }
}
