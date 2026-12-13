package com.stash.core.data.mix

import com.stash.core.data.prefs.StreamingPreference
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf

/** The Download switch as a test sees it: Download mode unless [streamOnly]. */
fun streamSwitch(streamOnly: Boolean = false): StreamingPreference =
    mockk { every { enabled } returns flowOf(streamOnly) }
