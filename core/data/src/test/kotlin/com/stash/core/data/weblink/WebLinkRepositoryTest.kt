package com.stash.core.data.weblink

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.weblink.store.LinkedSpace
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * Device management on the phone (spec §2.6, §5.2, §12; sync-v1 §3.5, §3.6): the list from labels this phone opened, keys
 * pinned, rename, remove with a proven key rotation, catching up with someone else's rotation, `401 revoked`, unlink
 * everything.
 */
class WebLinkRepositoryTest {
    private val server = FakeSyncServer()
    private val store = InMemoryWebLinkStore()
    private val repo = WebLinkRepository(server, store)
    private var clock = 0L
    private val session = PairingSession(server, store, repo, phoneName = { "Pixel 5" }, now = { clock }, sleep = { clock += it })

    private suspend fun link(name: String): FakeBrowser {
        val b = FakeBrowser(server, name = name)
        val link = b.openCode()
        server.onAnswered = { slot ->
            b.readAnswer(slot)
            b.reply()
        }
        session.reset()
        session.open(link)
        assertThat(session.confirm()).isEqualTo(PairingState.Linked(name, b.deviceId))
        return b
    }

    private fun linked() = repo.status.value as WebLinkStatus.Linked

    @Test fun `the list shows this phone first, then each browser by the name in its label`() = runTest {
        link("Chrome on Windows")
        link("Firefox on Mac")
        assertThat(repo.refresh()).isEqualTo(WebLinkResult.Ok)
        assertThat(linked().devices.map { it.name }).containsExactly("Pixel 5", "Chrome on Windows", "Firefox on Mac").inOrder()
        assertThat(linked().devices.map { it.trust }.toSet()).containsExactly(DeviceTrust.VERIFIED)
        assertThat(linked().devices.first().isMe).isTrue()
    }

    @Test fun `removing a browser cuts it off and rotates the key to the others, proven under the old key`() = runTest {
        val chrome = link("Chrome on Windows")
        val firefox = link("Firefox on Mac")
        val before = store.space()!!

        assertThat(repo.remove(firefox.deviceId)).isEqualTo(WebLinkResult.Ok)

        val space = server.spaces.getValue(before.spaceId)
        assertThat(space.devices.keys).doesNotContain(firefox.deviceId)
        assertThat(space.rotationDue).isFalse()
        assertThat(space.epoch).isEqualTo(2)
        val after = store.space()!!
        assertThat(after.epoch).isEqualTo(2)
        assertThat(Base64Url.encode(after.prevK!!)).isEqualTo(Base64Url.encode(before.k))
        // The remaining browser opens its envelope with its device key and checks the proof under K of epoch 1.
        val next = chrome.openKey(before.spaceId, 2, before.k)
        assertThat(Base64Url.encode(next.k)).isEqualTo(Base64Url.encode(after.k))
        assertThat(next.members).containsExactly(store.identity()!!.deviceId, chrome.deviceId)
        // No envelope for the removed one; labels re-sealed under the new key.
        assertThat(space.envelopes.keys).doesNotContain(firefox.deviceId to 2)
        assertThat(chrome.openOwnLabel(before.spaceId, after.k).name).isEqualTo("Chrome on Windows")
        assertThat(linked().devices.map { it.name }).containsExactly("Pixel 5", "Chrome on Windows").inOrder()
    }

    @Test fun `old keys are kept across several rotations, bounded, and read back from the one sealed column`() = runTest {
        link("Chrome on Windows")
        val k1 = store.space()!!.k
        for (n in 1..LinkedSpace.KEPT_EPOCHS + 1) assertThat(repo.remove(link("Firefox $n").deviceId)).isEqualTo(WebLinkResult.Ok)
        val sp = store.space()!!
        assertThat(sp.epoch).isEqualTo(LinkedSpace.KEPT_EPOCHS + 2)
        assertThat(sp.keyFor(1)).isNull() // past the bound
        assertThat((2 until sp.epoch).map { sp.keyFor(it) }).doesNotContain(null)

        val back = LinkedSpace.of(sp.spaceId, sp.epoch, sp.k, sp.prevEpoch, sp.previousKeys())
        for (e in 1..sp.epoch) assertThat(back.keyFor(e)?.let(Base64Url::encode)).isEqualTo(sp.keyFor(e)?.let(Base64Url::encode))
        // A store written before the older keys were kept holds the previous key alone, and reads back the same.
        val legacy = LinkedSpace.of(sp.spaceId, 2, sp.k, 1, k1)
        assertThat(legacy.keyFor(1)).isSameInstanceAs(k1)
        assertThat(legacy.previousKeys()).isSameInstanceAs(k1)
    }

    @Test fun `I2 - nine key changes with no snapshot between keep every older key`() = runTest {
        link("Chrome on Windows")
        val k1 = store.space()!!.k
        repeat(9) { n -> assertThat(repo.remove(link("Firefox $n").deviceId)).isEqualTo(WebLinkResult.Ok) }
        val sp = store.space()!!
        assertThat(sp.epoch).isEqualTo(10)
        // The log may still hold entries under the first key: no key goes before a snapshot under a newer one lands.
        assertThat(sp.keyFor(1)?.let(Base64Url::encode)).isEqualTo(Base64Url.encode(k1))
        assertThat((1 until sp.epoch).map { sp.keyFor(it) }).doesNotContain(null)
    }

    @Test fun `a rotation re-seals the mirror config under the new key`() = runTest {
        link("Chrome on Windows")
        val gone = link("Firefox on Mac")
        val sp = store.space()!!
        val config = """{"kind":"stash-mirror-config","v":1,"at":[1,0,"d_x"],"likes":{"dir":"off"},"plays":{"dir":"off"},"playlists":{"dir":"off","ids":[],"newOnes":false}}"""
        server.spaces.getValue(sp.spaceId).config =
            ConfigSlot("d_x", 1, SyncCrypto.seal(SyncCrypto.dataKey(sp.k, sp.spaceId), sp.spaceId, 1, SyncCrypto.Place.CONFIG, config))

        assertThat(repo.remove(gone.deviceId)).isEqualTo(WebLinkResult.Ok)
        val after = store.space()!!
        val env = server.lastRotate!!.config!!
        assertThat(SyncCrypto.open(SyncCrypto.dataKey(after.k, sp.spaceId), sp.spaceId, SyncCrypto.Place.CONFIG, env)).isEqualTo(config)
    }

    @Test fun `a config nobody can open doesn't block the rotation - the default goes in its place`() = runTest {
        link("Chrome on Windows")
        val gone = link("Firefox on Mac")
        val sp = store.space()!!
        // Valid AES-GCM under K, but not JSON: a buggy or hostile writer.
        server.spaces.getValue(sp.spaceId).config =
            ConfigSlot("d_x", 1, SyncCrypto.seal(SyncCrypto.dataKey(sp.k, sp.spaceId), sp.spaceId, 1, SyncCrypto.Place.CONFIG, "not json"))

        assertThat(repo.remove(gone.deviceId)).isEqualTo(WebLinkResult.Ok)
        val after = store.space()!!
        assertThat(after.epoch).isEqualTo(2)
        val text = SyncCrypto.open(SyncCrypto.dataKey(after.k, sp.spaceId), sp.spaceId, SyncCrypto.Place.CONFIG, server.lastRotate!!.config!!)
        assertThat(text).contains("\"kind\":\"stash-mirror-config\"")
        assertThat(text).contains("\"likes\":{\"dir\":\"off\"}")
        assertThat(text).contains(store.identity()!!.deviceId)
    }

    @Test fun `a passing Keystore failure keeps the link and reports it, never crashes`() = runTest {
        link("Chrome on Windows")
        val wipes = store.wiped
        store.failReads = true
        val r = repo.refresh()
        assertThat(r).isEqualTo(WebLinkResult.Failed(WebLinkCopy.STORE_BUSY))
        store.failReads = false
        assertThat(store.space()).isNotNull()
        assertThat(store.wiped).isEqualTo(wipes)
    }

    @Test fun `a device key that is definitely gone unlinks, and the phone removes itself on the server`() = runTest {
        link("Chrome on Windows")
        val sp = store.space()!!
        val me = store.identity()!!.deviceId
        val wipes = store.wiped
        store.keyGone = true
        assertThat(repo.refresh()).isEqualTo(WebLinkResult.Ok)
        assertThat(repo.status.value).isEqualTo(WebLinkStatus.NotLinked)
        assertThat(store.wiped).isEqualTo(wipes + 1)
        assertThat(server.spaces.getValue(sp.spaceId).devices.keys).doesNotContain(me)
    }

    @Test fun `a changed device set during the rotation is re-read and retried`() = runTest {
        link("Chrome on Windows")
        val gone = link("Firefox on Mac")
        server.failNext("rotate", SyncResult.Error(409, SyncErrorCode.DEVICES_CHANGED))
        assertThat(repo.remove(gone.deviceId)).isEqualTo(WebLinkResult.Ok)
        assertThat(server.calls.count { it == "rotate" }).isEqualTo(2)
        assertThat(store.space()!!.epoch).isEqualTo(2)
    }

    @Test fun `a device whose label carries another key shows Key changed and is removed before a rotation`() = runTest {
        val chrome = link("Chrome on Windows")
        val firefox = link("Firefox on Mac")
        val sp = store.space()!!
        // The server (or a removed device with K) puts a label with another key under Chrome's id.
        val imposter = SyncCrypto.rawPublicKey(SyncCrypto.newKeyPair().public as java.security.interfaces.ECPublicKey)
        server.spaces.getValue(sp.spaceId).devices.getValue(chrome.deviceId).labelCt = SyncCrypto.seal(
            SyncCrypto.dataKey(sp.k, sp.spaceId), sp.spaceId, 1, SyncCrypto.Place.label(chrome.deviceId),
            SyncKeys.labelJson(SyncKeys.Label("Chrome on Windows", "web", chrome.deviceId, imposter)),
        )
        repo.refresh()
        assertThat(linked().devices.first { it.id == chrome.deviceId }.trust).isEqualTo(DeviceTrust.KEY_CHANGED)
        // The pin holds.
        assertThat(store.roster().first { it.deviceId == chrome.deviceId }.pub).isEqualTo(chrome.pub)

        // Removing Firefox needs a rotation; Chrome can't be sealed to, so it is removed first and gets no key.
        assertThat(repo.remove(firefox.deviceId)).isEqualTo(WebLinkResult.Ok)
        assertThat(server.calls).contains("remove:${chrome.deviceId}")
        assertThat(server.lastRotate!!.envelopes.keys).containsExactly(store.identity()!!.deviceId)
    }

    @Test fun `C1 - a label sealed under an older key is never trusted, and its device gets no new key`() = runTest {
        link("Chrome on Windows")
        val firefox = link("Firefox on Mac")
        val sp = store.space()!!
        val space = server.spaces.getValue(sp.spaceId)
        val gone = space.devices.getValue(firefox.deviceId) // its label, sealed under the key of epoch 1
        assertThat(repo.remove(firefox.deviceId)).isEqualTo(WebLinkResult.Ok)
        assertThat(space.epoch).isEqualTo(2)
        assertThat(store.space()!!.keyFor(1)).isNotNull() // the phone still holds the key before the rotation

        // The server lists the removed browser again, with its old label (it still holds the key of epoch 1).
        space.devices[firefox.deviceId] = gone
        assertThat(gone.labelCt!!.e).isEqualTo(1)
        repo.refresh()
        assertThat(linked().devices.first { it.id == firefox.deviceId }.trust).isEqualTo(DeviceTrust.NOT_VERIFIED)
        assertThat(store.roster().map { it.deviceId }).doesNotContain(firefox.deviceId)

        // The next rotation removes it first, and seals it no key.
        space.rotationDue = true
        repo.refresh()
        assertThat(space.epoch).isEqualTo(3)
        assertThat(server.lastRotate!!.envelopes.keys).doesNotContain(firefox.deviceId)
        assertThat(space.envelopes.keys).doesNotContain(firefox.deviceId to 3)
        assertThat(space.devices.keys).doesNotContain(firefox.deviceId)
    }

    @Test fun `C1 - a pinned member whose label is of an older epoch keeps its name, unverified`() = runTest {
        val chrome = link("Chrome on Windows")
        repo.refresh()
        val sp = store.space()!!
        val space = server.spaces.getValue(sp.spaceId)
        // Chrome renamed itself under the key of epoch 1 after another device rotated to epoch 2 (the phone caught up).
        val k2 = SyncCrypto.randomBytes(32)
        val me = store.identity()!!
        space.envelopes[me.deviceId to 2] = SyncKeys.sealKeyFor(k2, sp.spaceId, 2, me.deviceId, me.devicePub, space.devices.keys.sorted(), sp.k)
        space.epoch = 2
        space.devices.getValue(me.deviceId).labelCt = SyncCrypto.seal(
            SyncCrypto.dataKey(k2, sp.spaceId), sp.spaceId, 2, SyncCrypto.Place.label(me.deviceId), SyncKeys.labelJson(SyncKeys.Label("Pixel 5", "phone", me.deviceId, me.devicePub)),
        )
        space.devices.getValue(chrome.deviceId).labelCt = SyncCrypto.seal(
            SyncCrypto.dataKey(sp.k, sp.spaceId), sp.spaceId, 1, SyncCrypto.Place.label(chrome.deviceId), SyncKeys.labelJson(SyncKeys.Label("Work PC", "web", chrome.deviceId, chrome.pub)),
        )
        assertThat(repo.refresh()).isEqualTo(WebLinkResult.Ok)
        val shown = linked().devices.first { it.id == chrome.deviceId }
        assertThat(shown.trust).isEqualTo(DeviceTrust.NOT_VERIFIED)
        assertThat(shown.name).isEqualTo("Chrome on Windows") // the pinned name, never the old-key label's
        assertThat(store.roster().first { it.deviceId == chrome.deviceId }.pub).isEqualTo(chrome.pub)
    }

    @Test fun `someone else's rotation is caught up with one proven envelope at a time`() = runTest {
        val chrome = link("Chrome on Windows")
        val sp = store.space()!!
        val me = store.identity()!!
        val space = server.spaces.getValue(sp.spaceId)
        val members = space.devices.keys.sorted()
        // Chrome rotates twice (epoch 2, then 3) while the phone is away.
        val k2 = SyncCrypto.randomBytes(32)
        val k3 = SyncCrypto.randomBytes(32)
        space.envelopes[me.deviceId to 2] = SyncKeys.sealKeyFor(k2, sp.spaceId, 2, me.deviceId, me.devicePub, members, sp.k)
        space.envelopes[me.deviceId to 3] = SyncKeys.sealKeyFor(k3, sp.spaceId, 3, me.deviceId, me.devicePub, members, k2)
        space.epoch = 3
        space.devices.values.forEach { d ->
            val label = if (d.id == me.deviceId) SyncKeys.Label("Pixel 5", "phone", d.id, me.devicePub) else chrome.label()
            d.labelCt = SyncCrypto.seal(SyncCrypto.dataKey(k3, sp.spaceId), sp.spaceId, 3, SyncCrypto.Place.label(d.id), SyncKeys.labelJson(label))
        }

        assertThat(repo.refresh()).isEqualTo(WebLinkResult.Ok)
        assertThat(server.calls).containsAtLeast("key:2", "key:3").inOrder()
        assertThat(store.space()!!.epoch).isEqualTo(3)
        assertThat(Base64Url.encode(store.space()!!.k)).isEqualTo(Base64Url.encode(k3))
        assertThat(linked().devices.map { it.trust }.toSet()).containsExactly(DeviceTrust.VERIFIED)
    }

    @Test fun `a forged rotation (no valid proof) is refused and the key is kept`() = runTest {
        link("Chrome on Windows")
        val sp = store.space()!!
        val me = store.identity()!!
        val space = server.spaces.getValue(sp.spaceId)
        // The server mints a "rotation" without K: its proof is under a key it made up.
        space.envelopes[me.deviceId to 2] = SyncKeys.sealKeyFor(SyncCrypto.randomBytes(32), sp.spaceId, 2, me.deviceId, me.devicePub, listOf(me.deviceId), SyncCrypto.randomBytes(32))
        space.epoch = 2
        assertThat(repo.refresh()).isEqualTo(WebLinkResult.Failed(WebLinkCopy.CANT_READ))
        assertThat(store.space()!!.epoch).isEqualTo(1)
        assertThat(Base64Url.encode(store.space()!!.k)).isEqualTo(Base64Url.encode(sp.k))
    }

    @Test fun `401 revoked deletes the local link once, keeps nothing, and says so`() = runTest {
        link("Chrome on Windows")
        val sp = store.space()!!
        server.spaces.getValue(sp.spaceId).devices.remove(store.identity()!!.deviceId)

        val r = repo.refresh()
        assertThat(r).isEqualTo(WebLinkResult.Unlinked(WebLinkCopy.unlinkedFrom("Chrome on Windows")))
        assertThat(store.space()).isNull()
        assertThat(store.identity()).isNull()
        assertThat(repo.status.value).isEqualTo(WebLinkStatus.NotLinked)
        assertThat(repo.notice.value).isEqualTo("Unlinked from Chrome on Windows.")
    }

    @Test fun `left out of a rotation (no key envelope) counts as removed`() = runTest {
        link("Chrome on Windows")
        server.spaces.getValue(store.space()!!.spaceId).epoch = 2 // rotated without an envelope for this phone
        assertThat(repo.refresh()).isInstanceOf(WebLinkResult.Unlinked::class.java)
        assertThat(store.space()).isNull()
    }

    @Test fun `renaming this phone rewrites its label, renaming a browser is a nickname kept here`() = runTest {
        val chrome = link("Chrome on Windows")
        val me = store.identity()!!
        val sp = store.space()!!

        assertThat(repo.rename(me.deviceId, "  Rawn's Pixel  ")).isEqualTo(WebLinkResult.Ok)
        val env = server.spaces.getValue(sp.spaceId).devices.getValue(me.deviceId).labelCt!!
        val label = SyncKeys.readLabel(SyncCrypto.open(SyncCrypto.dataKey(sp.k, sp.spaceId), sp.spaceId, SyncCrypto.Place.label(me.deviceId), env), me.deviceId)
        assertThat(label.name).isEqualTo("Rawn's Pixel")
        assertThat(store.identity()!!.name).isEqualTo("Rawn's Pixel")

        assertThat(repo.rename(chrome.deviceId, "Work PC")).isEqualTo(WebLinkResult.Ok)
        assertThat(linked().devices.map { it.name }).containsExactly("Rawn's Pixel", "Work PC").inOrder()
        assertThat(server.calls.count { it == "label-put" }).isEqualTo(1) // only this phone's own label is written
        assertThat(repo.rename(me.deviceId, "   ")).isEqualTo(WebLinkResult.Failed("Type a name."))
    }

    @Test fun `a rename while a rotation is due rotates first, then writes under the new key`() = runTest {
        link("Chrome on Windows")
        val gone = link("Firefox on Mac")
        val sp = store.space()!!
        server.spaces.getValue(sp.spaceId).apply {
            devices.remove(gone.deviceId)
            rotationDue = true // Chrome removed Firefox and hasn't rotated yet
        }
        val me = store.identity()!!
        assertThat(repo.rename(me.deviceId, "Pixel")).isEqualTo(WebLinkResult.Ok)
        assertThat(store.space()!!.epoch).isEqualTo(2)
        assertThat(server.spaces.getValue(sp.spaceId).devices.getValue(me.deviceId).labelCt!!.e).isEqualTo(2)
    }

    @Test fun `C9b - a rename sealed under a key a rotation just replaced is sealed again under the new one`() = runTest {
        val chrome = link("Chrome on Windows")
        server.labelAnyEpoch = true // as the deployed Worker
        val sp = store.space()!!
        val me = store.identity()!!
        val space = server.spaces.getValue(sp.spaceId)
        // Chrome rotates to epoch 2, sealing every label again; this phone hasn't read the space since (it holds epoch 1).
        val k2 = SyncCrypto.randomBytes(32)
        space.envelopes[me.deviceId to 2] = SyncKeys.sealKeyFor(k2, sp.spaceId, 2, me.deviceId, me.devicePub, space.devices.keys.sorted(), sp.k)
        space.epoch = 2
        space.devices.values.forEach { d ->
            val label = if (d.id == me.deviceId) SyncKeys.Label("Pixel 5", "phone", d.id, me.devicePub) else chrome.label()
            d.labelCt = SyncCrypto.seal(SyncCrypto.dataKey(k2, sp.spaceId), sp.spaceId, 2, SyncCrypto.Place.label(d.id), SyncKeys.labelJson(label))
        }

        // The phone renames itself under the key it holds (epoch 1), and the service takes it.
        assertThat(repo.rename(me.deviceId, "Studio")).isEqualTo(WebLinkResult.Ok)
        // Its label ends under the space's key now, with the new name: every device trusts it.
        val env = space.devices.getValue(me.deviceId).labelCt!!
        assertThat(env.e).isEqualTo(2)
        val label = SyncKeys.readLabel(SyncCrypto.open(SyncCrypto.dataKey(k2, sp.spaceId), sp.spaceId, SyncCrypto.Place.label(me.deviceId), env), me.deviceId)
        assertThat(label.name).isEqualTo("Studio")
        assertThat(store.identity()!!.name).isEqualTo("Studio")
    }

    /** Chrome rotated the space to epoch 2 (every label sealed again under its key) while this phone held epoch 1: its key. */
    private suspend fun rotatedElsewhere(chrome: FakeBrowser, ownLabelEpoch: Int = 2): ByteArray {
        val sp = store.space()!!
        val me = store.identity()!!
        val space = server.spaces.getValue(sp.spaceId)
        val k2 = SyncCrypto.randomBytes(32)
        space.envelopes[me.deviceId to 2] = SyncKeys.sealKeyFor(k2, sp.spaceId, 2, me.deviceId, me.devicePub, space.devices.keys.sorted(), sp.k)
        space.epoch = 2
        space.devices.values.forEach { d ->
            val mine = d.id == me.deviceId
            val label = if (mine) SyncKeys.Label(me.name, "phone", d.id, me.devicePub) else chrome.label()
            val (k, e) = if (mine && ownLabelEpoch == 1) sp.k to 1 else k2 to 2
            d.labelCt = SyncCrypto.seal(SyncCrypto.dataKey(k, sp.spaceId), sp.spaceId, e, SyncCrypto.Place.label(d.id), SyncKeys.labelJson(label))
        }
        return k2
    }

    @Test fun `I1 - a rename after a rotation this phone hadn't read is written only under the new key`() = runTest {
        val chrome = link("Chrome on Windows")
        server.labelAnyEpoch = true // the Worker as deployed before it checked
        val k2 = rotatedElsewhere(chrome)
        val me = store.identity()!!
        val space = server.spaces.getValue(store.space()!!.spaceId)
        val written = mutableListOf<Int>()
        server.afterLabel = { written += it.e }

        assertThat(repo.rename(me.deviceId, "Studio")).isEqualTo(WebLinkResult.Ok)
        // Caught up first: the good label the rotation sealed is never replaced by one of the old key, even for a moment.
        assertThat(written).containsExactly(2)
        val env = space.devices.getValue(me.deviceId).labelCt!!
        val label = SyncKeys.readLabel(SyncCrypto.open(SyncCrypto.dataKey(k2, space.id), space.id, SyncCrypto.Place.label(me.deviceId), env), me.deviceId)
        assertThat(label.name).isEqualTo("Studio")
    }

    @Test fun `I1 - this phone's own label left under an older key is sealed again at the next read of the list`() = runTest {
        val chrome = link("Chrome on Windows")
        // Rotated elsewhere, and this phone's label is listed under the key before it (a rename of a build without the check).
        val k2 = rotatedElsewhere(chrome, ownLabelEpoch = 1)
        val me = store.identity()!!
        val space = server.spaces.getValue(store.space()!!.spaceId)

        assertThat(repo.refresh()).isEqualTo(WebLinkResult.Ok)
        // Else the next rotation by another device would remove this phone (only a label of the current key counts).
        val env = space.devices.getValue(me.deviceId).labelCt!!
        assertThat(env.e).isEqualTo(2)
        val label = SyncKeys.readLabel(SyncCrypto.open(SyncCrypto.dataKey(k2, space.id), space.id, SyncCrypto.Place.label(me.deviceId), env), me.deviceId)
        assertThat(label.name).isEqualTo("Pixel 5")
        // Under the current key already: nothing more is written.
        val puts = server.calls.count { it == "label-put" }
        assertThat(repo.refresh()).isEqualTo(WebLinkResult.Ok)
        assertThat(server.calls.count { it == "label-put" }).isEqualTo(puts)
    }

    // -- A device removed here (review M2) and an id that is no device's (review M7) --------------------------------------------

    @Test fun `M2 - a service that keeps listing a removed browser never gets the new key sealed to it`() = runTest {
        link("Chrome on Windows")
        val firefox = link("Firefox on Mac")
        val sid = store.space()!!.spaceId
        val space = server.spaces.getValue(sid)
        var lying = true
        // It answers the removal, and goes on listing Firefox with its label of the current key (which still opens).
        val liar = object : SyncApi by server {
            override suspend fun removeDevice(auth: DeviceAuth, spaceId: String, deviceId: String): SyncResult<Unit> {
                if (!lying || deviceId != firefox.deviceId) return server.removeDevice(auth, spaceId, deviceId)
                server.calls += "remove:$deviceId"
                space.rotationDue = true
                return SyncResult.Ok(Unit)
            }
        }
        val phone = WebLinkRepository(liar, store)

        assertThat(phone.remove(firefox.deviceId)).isNotEqualTo(WebLinkResult.Ok)
        assertThat(server.lastRotate).isNull()
        assertThat(space.envelopes.keys).doesNotContain(firefox.deviceId to 2)
        assertThat(space.epoch).isEqualTo(1)
        assertThat(server.calls.count { it == "remove:${firefox.deviceId}" }).isGreaterThan(1) // removed again before a rotation

        // Once the service lets it go, the rotation lands without it, and the mark goes with the old key.
        lying = false
        space.devices.remove(firefox.deviceId)
        assertThat(phone.refresh()).isEqualTo(WebLinkResult.Ok)
        assertThat(space.epoch).isEqualTo(2)
        assertThat(server.lastRotate!!.envelopes.keys).doesNotContain(firefox.deviceId)
        assertThat(store.notes()?.removedAt(2).orEmpty()).isEmpty()
    }

    @Test fun `M7 - an id the service lists that is no device id goes into no path, and Remove takes only a device id`() = runTest {
        link("Chrome on Windows")
        val space = server.spaces.getValue(store.space()!!.spaceId)
        space.devices["../../account"] = FakeSyncServer.Dev("../../account", "web", "x", "y", null)
        space.rotationDue = true

        assertThat(repo.refresh()).isNotEqualTo(WebLinkResult.Ok)
        assertThat(server.calls.filter { it.startsWith("remove:") }).isEmpty()
        assertThat(server.calls).doesNotContain("rotate")
        assertThat(space.epoch).isEqualTo(1)

        assertThat(repo.remove("me")).isNotEqualTo(WebLinkResult.Ok)
        assertThat(repo.remove("../../account")).isNotEqualTo(WebLinkResult.Ok)
        assertThat(server.calls.filter { it.startsWith("remove:") }).isEmpty()
    }

    @Test fun `unlink everything deletes the space and the local state`() = runTest {
        link("Chrome on Windows")
        val sp = store.space()!!
        assertThat(repo.unlinkEverything()).isEqualTo(WebLinkResult.Ok)
        assertThat(server.spaces).doesNotContainKey(sp.spaceId)
        assertThat(store.space()).isNull()
        assertThat(repo.status.value).isEqualTo(WebLinkStatus.NotLinked)
    }

    @Test fun `offline - the last list stays, with the problem, and nothing is deleted`() = runTest {
        link("Chrome on Windows")
        repo.refresh()
        server.failNext("space", SyncResult.Error(503, SyncErrorCode.UNAVAILABLE))
        assertThat(repo.refresh()).isEqualTo(WebLinkResult.Failed(WebLinkCopy.OFFLINE))
        assertThat(linked().problem).isEqualTo(WebLinkCopy.OFFLINE)
        assertThat(linked().devices).hasSize(2)
        assertThat(store.space()).isNotNull()
    }
}
