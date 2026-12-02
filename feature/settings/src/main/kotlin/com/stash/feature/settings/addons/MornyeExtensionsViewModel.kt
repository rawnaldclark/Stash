package com.stash.feature.settings.addons

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.stash.core.addons.MornyeAction
import com.stash.core.addons.MornyeActionResult
import com.stash.core.addons.MornyeField
import com.stash.core.addons.MornyeVerification
import com.stash.core.addons.MornyeVerifyFlow
import com.stash.core.mornye.MornyeAccess
import com.stash.core.mornye.MornyeCatalogueEntry
import com.stash.core.mornye.MornyeExtension
import com.stash.core.mornye.MornyeRepository
import com.stash.core.mornye.MornyeState
import com.stash.data.download.lossless.addon.MornyeManager
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Settings › Add-ons › Mornye extensions, the PC's `MornyeExtensions.svelte` on the phone: what is installed and what the
 * repositories offer, one extension's settings and sign-in, install from a file, and the repositories. Everything goes
 * through [MornyeManager]; this holds only what is on screen. Nothing here logs what an extension says.
 */
@HiltViewModel
class MornyeExtensionsViewModel @Inject constructor(
    private val manager: MornyeManager,
    verification: MornyeVerification,
    @ApplicationContext private val context: Context,
) : ViewModel() {

    /** The list as the screen draws it. */
    data class Ui(
        val available: Boolean = true,
        val loaded: Boolean = false,
        val installed: List<MornyeExtension> = emptyList(),
        val catalogue: List<MornyeCatalogueEntry> = emptyList(),
        val repositories: List<MornyeRepository> = emptyList(),
        /** What is going on now (an install, a refresh), so its button says so and the others wait. */
        val busy: String? = null,
        /** The last failure, in words for the person. */
        val wrong: String? = null,
    )

    /** One extension's open panel: its form, what is typed, and what it last said. */
    data class Panel(
        val key: String,
        val loading: Boolean = true,
        val fields: List<MornyeField> = emptyList(),
        val saved: Map<String, Any?> = emptyMap(),
        /** Only what the person touched. */
        val edited: Map<String, Any?> = emptyMap(),
        val actions: List<MornyeAction> = emptyList(),
        val access: MornyeAccess? = null,
        val said: String? = null,
        val form: MornyeActionResult.Form? = null,
        val formValues: Map<String, Any?> = emptyMap(),
    )

    private val uiState = MutableStateFlow(Ui(available = manager.available))
    val ui: StateFlow<Ui> = uiState.asStateFlow()

    private val panelState = MutableStateFlow<Panel?>(null)
    val panel: StateFlow<Panel?> = panelState.asStateFlow()

    /** Extension sign-ins were reset (the key that seals them was made again). */
    val keyWasReplaced: StateFlow<Boolean> = kotlinx.coroutines.flow.combine(manager.keyWasReplaced, manager.resetSeen) { replaced, seen -> replaced && !seen }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** "OK" on the notice: it is not shown again in this run. */
    fun resetNoticeSeen() = manager.acknowledgeReset()

    /** The verification page, in the screen of its own the Add-ons list uses. */
    val verify = MornyeVerifyFlow(verification, viewModelScope)

    override fun onCleared() {
        verify.release()
        super.onCleared()
    }

    init {
        if (manager.available) {
            viewModelScope.launch { apply(manager.read()) }
            // A verification that finished: what the extension needs has changed.
            viewModelScope.launch {
                verify.said.collect {
                    apply(manager.read())
                    panelState.value?.let { loadPanel(it.key) }
                }
            }
        }
    }

    private fun apply(result: MornyeManager.Result<MornyeState>) {
        when (result) {
            is MornyeManager.Result.Ok -> uiState.update {
                it.copy(
                    loaded = true, installed = result.value.installed.sortedByDescending { x -> x.installedAt },
                    catalogue = result.value.catalogue, repositories = result.value.repositories, wrong = null,
                )
            }
            is MornyeManager.Result.Failed -> uiState.update { it.copy(loaded = true, wrong = result.message) }
        }
    }

    /** Runs one thing that changes the list; its button says [what] while it runs, and the others wait. */
    private fun act(what: String, call: suspend () -> MornyeManager.Result<MornyeState>) {
        if (uiState.value.busy != null) return
        uiState.update { it.copy(busy = what, wrong = null) }
        viewModelScope.launch {
            try {
                apply(call())
            } finally {
                uiState.update { it.copy(busy = null) }
            }
        }
    }

    fun refresh() = act(REFRESH) { manager.refresh() }

    fun install(repository: String, id: String) = act(repository + id) { manager.install(repository, id) }

    fun remove(key: String) {
        if (panelState.value?.key == key) panelState.value = null
        act(key) { manager.remove(key) }
    }

    fun setEnabled(key: String, on: Boolean) = act(key) { manager.setEnabled(key, on) }

    fun addRepository(url: String) = act(REPO) { manager.addRepository(url) }

    fun removeRepository(id: String) = act(REPO) { manager.removeRepository(id) }

    /**
     * Installs the package file at [uri] (the system picker's answer). It is copied into the app's cache (the engine reads a
     * path, not a content address), at most [MAX_PACKAGE_BYTES], installed, and the copy deleted.
     */
    fun installFrom(uri: Uri) = act(FILE) {
        val copy = withContext(Dispatchers.IO) { copyOf(uri) }
        if (copy == null) {
            MornyeManager.Result.Failed(context.getString(com.stash.feature.settings.R.string.settings_mornye_file_unreadable))
        } else {
            try {
                manager.installFile(copy.path)
            } finally {
                withContext(Dispatchers.IO) { runCatching { copy.delete() } }
            }
        }
    }

    private fun copyOf(uri: Uri): File? {
        val dir = File(context.cacheDir, "mornye-install").apply { mkdirs() }
        val target = File(dir, "package-${System.nanoTime()}.zip")
        return try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                target.outputStream().use { out ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        total += n
                        if (total > MAX_PACKAGE_BYTES) throw IOException("too big")
                        out.write(buffer, 0, n)
                    }
                }
                target
            } ?: run { target.delete(); null }
        } catch (e: IOException) {
            runCatching { target.delete() }
            null
        } catch (e: SecurityException) {
            runCatching { target.delete() }
            null
        }
    }

    // ---- one extension's panel

    /** Opens the panel of [key], or closes it when it is the one open. */
    fun togglePanel(key: String) {
        if (panelState.value?.key == key) {
            panelState.value = null
            return
        }
        panelState.value = Panel(key)
        loadPanel(key)
    }

    private fun loadPanel(key: String) {
        val extension = uiState.value.installed.firstOrNull { it.key == key } ?: return
        viewModelScope.launch {
            when (val got = manager.panel(key, extension.settings, extension.globalActions)) {
                is MornyeManager.Result.Ok -> panelState.update { p ->
                    if (p?.key != key) p else p.copy(
                        loading = false, fields = got.value.fields, saved = got.value.values, actions = got.value.actions,
                        access = got.value.access,
                    )
                }
                is MornyeManager.Result.Failed -> panelState.update { p -> if (p?.key != key) p else p.copy(loading = false, said = got.message) }
            }
        }
    }

    /** The person typed into a field. */
    fun edit(field: String, value: Any?) = panelState.update { p -> p?.copy(edited = p.edited + (field to value)) }

    fun editForm(field: String, value: Any?) = panelState.update { p -> p?.copy(formValues = p.formValues + (field to value)) }

    fun save() {
        val p = panelState.value ?: return
        viewModelScope.launch {
            when (val r = manager.save(p.key, p.fields, p.edited)) {
                is MornyeManager.Result.Ok -> {
                    panelState.update { now -> if (now?.key != p.key) now else now.copy(saved = r.value, edited = emptyMap(), said = context.getString(com.stash.feature.settings.R.string.settings_mornye_saved)) }
                    apply(manager.read())
                    loadPanel(p.key)
                }
                is MornyeManager.Result.Failed -> panelState.update { now -> if (now?.key != p.key) now else now.copy(said = r.message) }
            }
        }
    }

    /** Runs one of the extension's own actions (a button of its form, or one of its listed actions). */
    fun runAction(action: String) = runAction(action, null, null)

    /** Submits the form an action asked for. */
    fun submitForm() {
        val p = panelState.value ?: return
        val form = p.form ?: return
        val input = JsonObject(
            p.formValues.mapNotNull { (k, v) -> v?.let { k to (if (v is Boolean) JsonPrimitive(v) else JsonPrimitive(v.toString())) } }.toMap(),
        )
        runAction(form.submitAction, input, form.token)
    }

    private fun runAction(action: String, input: JsonObject?, token: String?) {
        val p = panelState.value ?: return
        viewModelScope.launch {
            when (val r = manager.runAction(p.key, action, input, token)) {
                is MornyeManager.Result.Ok -> {
                    val got = r.value
                    panelState.update { now ->
                        if (now?.key != p.key) now
                        else now.copy(
                            said = got.message ?: if (got.success) context.getString(com.stash.feature.settings.R.string.settings_mornye_done)
                            else context.getString(com.stash.feature.settings.R.string.settings_mornye_not_worked),
                            form = got.form, formValues = emptyMap(),
                        )
                    }
                    // A page the extension wants opened (a sign-in): held to http(s) like any verification page.
                    got.openPage?.let { verify.openPage(p.key, it) }
                    apply(manager.read())
                    loadPanel(p.key)
                }
                is MornyeManager.Result.Failed -> panelState.update { now -> if (now?.key != p.key) now else now.copy(said = r.message) }
            }
        }
    }

    /** Verify or sign in: the engine's page, shown by [verify]. */
    fun verifyNow(key: String) = verify.open(key)

    /** Forget a verification, or sign out. */
    fun signOut(key: String) {
        viewModelScope.launch {
            when (val r = manager.logout(key)) {
                is MornyeManager.Result.Ok -> {
                    // What the page left (its cookies and storage) goes with it: the page's own profile only, never the app's
                    // other sign-ins.
                    MornyeVerifyProfile.wipe(context)
                    apply(r)
                    panelState.update { now -> if (now?.key != key) now else now.copy(said = context.getString(com.stash.feature.settings.R.string.settings_mornye_signed_out)) }
                    loadPanel(key)
                }
                is MornyeManager.Result.Failed -> panelState.update { now -> if (now?.key != key) now else now.copy(said = r.message) }
            }
        }
    }

    companion object {
        const val REFRESH = "refresh"
        const val FILE = "file"
        const val REPO = "repo"

        /** A package bigger than this is not read (an extension is a few hundred KB). */
        const val MAX_PACKAGE_BYTES = 32L * 1024 * 1024
    }
}
