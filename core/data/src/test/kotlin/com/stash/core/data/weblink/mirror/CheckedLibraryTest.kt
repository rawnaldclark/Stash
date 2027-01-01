package com.stash.core.data.weblink.mirror

import com.google.common.truth.Truth.assertThat
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import org.junit.Test

/** [CheckedLibrary]: once a restore has put another library here, nothing the mirror writes reaches it. */
class CheckedLibraryTest {
    /** What only reads in [MirrorLibrary]. Everything else there, now or later, is a write and must be refused. */
    private val reads = setOf(
        "likes", "likeServices", "ownPlays", "ownPlayAt", "playlists", "listsHere", "shownNow", "playlist", "cover", "coverBytes",
    )

    private val all = MirrorLibrary::class.java.declaredMethods.filter { !it.isSynthetic && !Modifier.isStatic(it.modifiers) }

    @Test fun `after a restore every write is refused before it reaches the library, and only writes are`() {
        val reached = mutableListOf<String>()
        val library = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(MirrorLibrary::class.java)) { _, m, _ ->
            reached += m.name
            null
        } as MirrorLibrary
        var swapped = false
        val checked = CheckedLibrary(library) { if (swapped) throw LibrarySwapped() }
        fun refused() = all.filter { refuses(checked, it) }.map { it.name }

        assertThat(refused()).isEmpty()
        assertThat(reached).containsExactlyElementsIn(all.map { it.name })

        reached.clear()
        swapped = true
        assertThat(refused()).containsExactlyElementsIn(all.map { it.name } - reads)
        assertThat(reached).containsExactlyElementsIn(reads)
    }

    /** Whether [m] of [lib], called with values that say nothing, answers [LibrarySwapped]. */
    private fun refuses(lib: MirrorLibrary, m: Method): Boolean = try {
        m.invoke(lib, *m.parameterTypes.map(::some).toTypedArray())
        false
    } catch (e: InvocationTargetException) {
        if (e.targetException is LibrarySwapped) true else throw e
    }

    private fun some(type: Class<*>): Any? = when (type) {
        List::class.java -> emptyList<Any>()
        Set::class.java -> emptySet<Any>()
        Long::class.javaPrimitiveType -> 0L
        Int::class.javaPrimitiveType -> 0
        Boolean::class.javaPrimitiveType -> false
        String::class.java -> ""
        LocalCover::class.java -> LocalCover.None
        Continuation::class.java -> Continuation<Any?>(EmptyCoroutineContext) {}
        else -> null
    }
}
