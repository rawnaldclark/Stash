package com.stash.core.addons

import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.json.Json
import org.junit.Test

/** `mornye.` ids belong to Mornye extensions: a manifest read over HTTP, in any dialect, cannot take one. */
class MornyeIdRefusalTest {
    private fun json(text: String) = Json.parseToJsonElement(text)

    private fun v1(id: String) = json("""{"stash":1,"id":"$id","name":"X","version":"1","kind":"server","resources":["search"]}""")

    @Test fun `a v1 manifest with a mornye id is refused, one without is not`() {
        val refused = runCatching { AddonValidator.manifest(v1("mornye.qobuz")) }.exceptionOrNull()
        assertThat((refused as AddonContractException).path).isEqualTo("/id")
        assertThat(runCatching { AddonValidator.manifest(v1("qobuz")) }.exceptionOrNull()).isNull()
        // Only the prefix is the rule: a name that merely contains it is fine.
        assertThat(runCatching { AddonValidator.manifest(v1("not-mornye.x")) }.exceptionOrNull()).isNull()
    }

    @Test fun `a v0 manifest with a mornye id is refused on its id`() {
        val manifest = json("""{"stash":0,"id":"mornye.jio","name":"X","version":"1","runtime":"remote","resources":["search"],"stream":{}}""")
        val refused = runCatching { AddonV0.manifest(manifest) }.exceptionOrNull()
        assertThat((refused as AddonContractException).path).isEqualTo("/id")
    }

    @Test fun `an Eclipse manifest with a mornye id is refused on its id, in any case`() {
        for (id in listOf("mornye.jio", "Mornye.Jio")) {
            val manifest = json("""{"id":"$id","name":"X","version":"1","resources":["search","stream"]}""")
            val refused = runCatching { AddonEclipse.manifest(manifest) }.exceptionOrNull()
            assertThat((refused as AddonContractException).path).isEqualTo("/id")
        }
    }
}
