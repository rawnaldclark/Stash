package com.stash.core.addons

import android.content.Context
import com.stash.core.mornye.MornyeEngine
import com.stash.core.mornye.MornyeExtension
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Which Mornye extension's verification has run out, to say so once. Tidal's and Amazon Music's end by themselves, sometimes
 * within the hour, and the songs then come from the next source without a word (Pixel 5, 2026-12-29): what was missing was
 * someone to say that it takes one more look at their page.
 *
 * Once per time it runs out: [told] is kept over a restart, and forgotten when the extension is verified again. Not for an
 * extension that was never verified or was signed out of (its row says what it needs), nor for one that is switched off.
 */
@Singleton
class MornyeRunOut internal constructor(
    private val installed: StateFlow<List<MornyeExtension>>,
    private val store: Store,
) {
    @Inject
    constructor(engine: MornyeEngine, store: PrefsStore) : this(engine.installed, store)

    /** An extension whose verification has run out: its [key] in the engine, and its [name] as Settings shows it. */
    data class RanOut(val key: String, val name: String)

    /** Null until [start] has read it: nothing is said before that. */
    private val said = MutableStateFlow<Set<String>?>(null)

    /** The one to tell the listener about now, or null. */
    val pending: Flow<RanOut?> = combine(installed, said.filterNotNull()) { all, said ->
        all.firstOrNull { it.key !in said && hasRunOut(it) }?.let { RanOut(it.key, it.displayName.ifBlank { it.name }) }
    }.distinctUntilChanged()

    /** Reads what was said before, and forgets it for every extension that is verified again. */
    fun start(scope: CoroutineScope) {
        scope.launch(Dispatchers.IO) {
            said.value = store.read()
            // An extension that is not in the list says nothing: the list is empty until the engine has read it.
            installed.collect { all -> change { it - all.filterNot { x -> x.access.ranOut }.map { x -> x.key }.toSet() } }
        }
    }

    /** The listener has seen it for [key]. */
    fun told(key: String) = change { it + key }

    private fun change(to: (Set<String>) -> Set<String>) {
        synchronized(store) {
            val before = said.value ?: return
            val after = to(before)
            if (after == before) return
            store.write(after)
            said.update { after }
        }
    }

    /** Where the keys that were told about are kept. */
    interface Store {
        fun read(): Set<String>
        fun write(keys: Set<String>)
    }

    /** On this phone only, like the extensions themselves (`data_extraction_rules.xml`). */
    class PrefsStore @Inject constructor(@ApplicationContext private val context: Context) : Store {
        private val prefs by lazy { context.getSharedPreferences("mornye_run_out", Context.MODE_PRIVATE) }

        override fun read(): Set<String> = prefs.getStringSet(TOLD, null).orEmpty().toSet()

        override fun write(keys: Set<String>) = prefs.edit().putStringSet(TOLD, keys).apply()
    }

    companion object {
        private const val TOLD = "told"

        internal fun hasRunOut(x: MornyeExtension): Boolean = x.enabled && x.playable && x.access.ranOut && !x.access.ready
    }
}
