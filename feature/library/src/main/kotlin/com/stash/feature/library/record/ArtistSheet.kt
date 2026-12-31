package com.stash.feature.library.record

import android.content.res.Resources
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.stash.core.data.recs.ArtistKey
import com.stash.core.ui.components.StashModalBottomSheet
import com.stash.core.ui.components.sheetBarsFollow
import com.stash.feature.library.R
import com.stash.core.ui.components.tvFocusRing
import com.stash.core.ui.components.tvFocusRingOf

/** An artist as these screens list them: the name, and a picture when there is one. */
internal data class ArtistRow(val name: String, val image: String?)

/**
 * "Leave out": the listener's artists with a tick each, and any other name as it is typed. A tick counts at once; there is nothing
 * to confirm. [says]: what leaving someone out does here.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LeaveOutSheet(artists: List<ArtistRow>, out: List<String>, says: String, onToggle: (String) -> Unit, onDismiss: () -> Unit) {
    StashModalBottomSheet(
        onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = Sheet, properties = sheetBarsFollow(Sheet),
    ) { LeaveOutList(artists, out, says, onToggle, onDismiss) }
}

@Composable
internal fun LeaveOutList(artists: List<ArtistRow>, out: List<String>, says: String, onToggle: (String) -> Unit, onDone: () -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    val keys = remember(out) { out.mapTo(HashSet()) { ArtistKey.of(it) } }
    // The ones left out lead, as they stood when the sheet opened, so a tick never moves a row away from the finger.
    val first = remember { out.map { name -> artists.firstOrNull { ArtistKey.of(it.name) == ArtistKey.of(name) } ?: ArtistRow(name, null) } }
    val all = remember(artists) { (first + artists).distinctBy { ArtistKey.of(it.name) } }
    val typed = query.trim()
    val rows = if (typed.isEmpty()) all else all.filter { it.name.contains(typed, ignoreCase = true) }
    Column(Modifier.fillMaxWidth().fillMaxHeight(0.9f).imePadding().navigationBarsPadding()) {
        Text(stringResource(R.string.record_leave_out), style = question(26), color = Paper, modifier = Modifier.padding(horizontal = 20.dp).semantics { heading() })
        Text(says, style = small(), color = Soft, modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 16.dp))
        SearchBox(query, { query = it.take(80) }, stringResource(R.string.record_any_artist), Modifier.padding(horizontal = 16.dp))
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)) {
            if (typed.length >= 2 && all.none { ArtistKey.of(it.name) == ArtistKey.of(typed) }) {
                item(key = "typed") { TickRow(typed, stringResource(R.string.record_not_in_stash), null, on = ArtistKey.of(typed) in keys) { onToggle(typed) } }
            }
            items(rows.take(200), key = { ArtistKey.of(it.name) }) { a -> TickRow(a.name, "", a.image, on = ArtistKey.of(a.name) in keys) { onToggle(a.name) } }
        }
        Box(Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 16.dp)) {
            Cta(if (out.isEmpty()) stringResource(R.string.mix_builder_done) else pluralStringResource(R.plurals.record_leave_out_done, out.size, out.size), onClick = onDone)
        }
    }
}

/** A search box on these dark screens. */
@Composable
internal fun SearchBox(query: String, onQuery: (String) -> Unit, hint: String, modifier: Modifier = Modifier) {
    val source = remember { MutableInteractionSource() }
    Row(
        modifier.tvFocusRingOf(source, RoundedCornerShape(27.dp)).fillMaxWidth().heightIn(min = 54.dp).clip(RoundedCornerShape(27.dp)).background(paper(0.09f)).padding(horizontal = 18.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Filled.Search, contentDescription = null, tint = Soft, modifier = Modifier.size(20.dp))
        val style = MaterialTheme.typography.bodyLarge.copy(fontSize = 17.sp)
        BasicTextField(
            value = query, onValueChange = onQuery, interactionSource = source, singleLine = true, textStyle = style.copy(color = Paper), cursorBrush = SolidColor(Paper),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, imeAction = ImeAction.Search),
            modifier = Modifier.weight(1f).padding(start = 12.dp).semantics { contentDescription = hint },
            decorationBox = { inner ->
                Box {
                    if (query.isEmpty()) Text(hint, style = style, color = paper(0.5f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                    inner()
                }
            },
        )
    }
}

/** A name with its picture and a round tick. */
@Composable
internal fun TickRow(name: String, sub: String, image: String?, on: Boolean, square: Boolean = false, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 66.dp).tvFocusRing(RoundedCornerShape(16.dp)).clip(RoundedCornerShape(16.dp)).clickable(role = Role.Checkbox, onClick = onClick).semantics { selected = on }.padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Portrait(name, image, 48.dp, shape = if (square) RoundedCornerShape(8.dp) else CircleShape)
        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
            Text(name, style = MaterialTheme.typography.titleSmall.copy(fontSize = 16.sp), color = Paper, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (sub.isNotBlank()) Text(sub, style = MaterialTheme.typography.bodySmall, color = paper(0.66f), maxLines = 1)
        }
        Box(Modifier.size(28.dp).clip(CircleShape).background(if (on) Paper else Color.Transparent).border(2.dp, if (on) Paper else paper(0.32f), CircleShape), contentAlignment = Alignment.Center) {
            if (on) Icon(Icons.Filled.Check, contentDescription = null, tint = Ink, modifier = Modifier.size(16.dp))
        }
    }
}

/** A picture of an artist or a playlist; with none, its first letter. */
@Composable
internal fun Portrait(name: String, image: String?, size: Dp, modifier: Modifier = Modifier, shape: Shape = CircleShape) {
    Box(modifier.size(size).clip(shape).background(paper(0.14f)), contentAlignment = Alignment.Center) {
        if (image != null) AsyncImage(model = image, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        else Text(name.take(1).uppercase(), style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold, fontSize = with(LocalDensity.current) { (size * 0.4f).toSp() }, lineHeight = TextUnit.Unspecified), color = Paper)
    }
}

/** What a "leave out" chip says: whose songs stay out, or that there is a way to. */
internal fun leaveOutLabel(out: List<String>, resources: Resources): String = when (out.size) {
    0 -> resources.getString(R.string.record_leave_out_add)
    1 -> resources.getString(R.string.record_without, out[0])
    else -> resources.getString(R.string.record_without_more, out[0], out.size - 1)
}
