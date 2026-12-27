package com.stash.feature.library.madeforyou

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** What [BotMaking] gives a session: the main thread, for as long as the session is kept. */
internal fun pageScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
