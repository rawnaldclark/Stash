package com.stash.data.cloud

import com.stash.core.data.db.dao.CloudDao
import com.stash.core.data.db.entity.CloudAccountEntity
import com.stash.core.model.CloudProvider
import com.stash.data.cloud.auth.CloudTokenManager
import dagger.Lazy
import io.mockk.coEvery
import io.mockk.mockk

/** A library no restore ever swapped, for the tests that aren't about restores. */
internal fun unrestoredLibrary() = LibraryAtStart(swaps = { 0L }, firstCount = { 0L })

/** The accounts of a library in which every number is "me" at [provider], for token tests that need no database. */
internal fun accountsOf(provider: CloudProvider): CloudDao = mockk {
    coEvery { getAccount(any()) } answers {
        CloudAccountEntity(id = firstArg(), provider = provider.id, remoteId = "me", displayName = "Me", connectedAt = 0)
    }
}

/** For the upload tests that don't look at sign-ins. */
internal fun noSignIns(): Lazy<CloudTokenManager> = Lazy { mockk(relaxed = true) }
