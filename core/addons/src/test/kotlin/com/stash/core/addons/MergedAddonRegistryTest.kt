package com.stash.core.addons

import com.google.common.truth.Truth.assertThat
import com.stash.addons.contract.AddonKind
import com.stash.addons.contract.Manifest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Test

class MergedAddonRegistryTest {
    private fun addon(id: String, base: String = "https://$id.example/") = InstalledAddon(
        base = base,
        manifest = Manifest(stash = 1, id = id, name = id, version = "1", kind = AddonKind.SERVER, resources = listOf("search")),
    )

    private class Extras(first: List<InstalledAddon>) : ExtraAddons {
        val flow = MutableStateFlow(first)
        override val addons = flow
        override val listed = MutableStateFlow<List<ExtraListing>>(emptyList())
    }

    @Test fun `the add-ons read over HTTP come first, the extras follow, and both kinds of change show`() = runBlocking<Unit> {
        val read = MutableStateFlow(listOf(addon("a")))
        val extras = Extras(listOf(addon("mornye.x", "mornye://x")))
        val scope = CoroutineScope(Dispatchers.Default)
        try {
            val merged = MergedAddonRegistry(read, extras, scope)
            assertThat(merged.addons.value.map { it.id }).containsExactly("a", "mornye.x").inOrder()
            read.value = listOf(addon("a"), addon("b"))
            extras.flow.value = emptyList()
            repeat(100) { if (merged.addons.value.size == 2 && merged.addons.value.none { it.id.startsWith("mornye.") }) return@repeat else delay(10) }
            assertThat(merged.addons.value.map { it.id }).containsExactly("a", "b").inOrder()
        } finally {
            scope.cancel()
        }
    }
}
