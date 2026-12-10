package com.stash.feature.settings

import android.content.Context

/** Where a search result lives; the hub opens that page. */
enum class SettingsPage { PLAYBACK, AUDIO, LOSSLESS_SOURCES, EQUALIZER, ADDONS, ACCOUNTS, LIBRARY, YOUR_STASH, APPEARANCE, HOME_LAYOUT, ABOUT }

/**
 * One searchable setting: its name as the screen shows it, the page it is on,
 * and the other words people use for it ("eq", "dark mode", "dac").
 */
data class SettingsSearchEntry(
    val title: String,
    val page: SettingsPage,
    val keywords: List<String> = emptyList(),
)

/**
 * Settings search. Every query word must match the start of a word in the
 * setting's name, its synonyms, or its page's name, so "dark theme", "bit
 * perfect" and "eq" all land. Settings whose name matches come first, then
 * the rest in index order (which follows the screens).
 */
fun searchSettings(
    query: String,
    index: List<SettingsSearchEntry>,
    pageTitle: (SettingsPage) -> String,
): List<SettingsSearchEntry> {
    val tokens = normalize(query).split(' ').filter { it.isNotEmpty() }
    if (tokens.isEmpty()) return emptyList()
    return index
        .mapIndexedNotNull { i, entry ->
            val titleWords = words(entry.title)
            val all = titleWords + entry.keywords.flatMap(::words) + words(pageTitle(entry.page))
            if (!tokens.all { t -> all.any { it.startsWith(t) } }) return@mapIndexedNotNull null
            val rank = when {
                normalize(entry.title).startsWith(normalize(query)) -> 0
                tokens.all { t -> titleWords.any { it.startsWith(t) } } -> 1
                else -> 2
            }
            Triple(rank, i, entry)
        }
        .sortedWith(compareBy({ it.first }, { it.second }))
        .map { it.third }
}

/**
 * The index the hub searches: Your Stash's entries only when the app can open it ([yourStash]: the link is switched on in
 * this build), so a result never leads nowhere.
 */
internal fun searchableIndex(index: List<SettingsSearchEntry>, yourStash: Boolean): List<SettingsSearchEntry> =
    if (yourStash) index else index.filter { it.page != SettingsPage.YOUR_STASH }

private fun normalize(s: String): String =
    s.lowercase().replace(Regex("[^a-z0-9]+"), " ").trim()

/**
 * "Wi-Fi" → [wi, fi, wifi]: each pair of neighbouring words joined too, so
 * "wifi" finds "Wi-Fi" and "lastfm" finds "Last.fm".
 */
private fun words(s: String): List<String> {
    val parts = normalize(s).split(' ').filter { it.isNotEmpty() }
    return parts + parts.zipWithNext { a, b -> a + b }
}

/**
 * Every setting the hub can find, in screen order. Names come from the same
 * strings the screens use where there is one, so a renamed row stays findable.
 */
internal fun settingsSearchIndex(context: Context): List<SettingsSearchEntry> = settingsSearchIndex(context::getString)

/** [settingsSearchIndex] with the string lookup handed in ([s]: a string resource id to its text), for the unit test. */
internal fun settingsSearchIndex(s: (Int) -> String): List<SettingsSearchEntry> {
    return listOf(
        // Playback
        SettingsSearchEntry(s(R.string.settings_stream_on_cellular_title), SettingsPage.PLAYBACK, listOf("mobile data", "5g", "lte")),
        // The mode's names before 2026-11-01 stay findable: "stream only", "download mode".
        SettingsSearchEntry(s(R.string.settings_search_online_or_offline), SettingsPage.PLAYBACK, listOf("stream only", "download mode", "mode")),
        SettingsSearchEntry(s(R.string.settings_autoplay_radio_title), SettingsPage.PLAYBACK, listOf("endless", "keep playing", "continue")),
        SettingsSearchEntry(s(R.string.settings_crossfade_title), SettingsPage.PLAYBACK, listOf("fade", "gapless", "transition")),
        SettingsSearchEntry(s(R.string.settings_headphone_resume_on_reconnect_title), SettingsPage.PLAYBACK, listOf("bluetooth", "earbuds", "unplug", "auto play", "dac")),
        SettingsSearchEntry(s(R.string.settings_lyrics_section), SettingsPage.PLAYBACK, listOf("lrc", "synced", "karaoke", "apple music")),
        SettingsSearchEntry(s(R.string.settings_search_battery_saver), SettingsPage.PLAYBACK, listOf("power saving", "animations", "prefetch")),
        // Audio & Quality
        SettingsSearchEntry(s(R.string.settings_lossless_title), SettingsPage.AUDIO, listOf("flac", "hifi", "hi res", "quality", "youtube", "lossy")),
        SettingsSearchEntry(s(R.string.settings_streaming_on_wifi_title), SettingsPage.AUDIO, listOf("quality", "bitrate")),
        SettingsSearchEntry(s(R.string.settings_streaming_on_cellular_title), SettingsPage.AUDIO, listOf("quality", "mobile data")),
        SettingsSearchEntry(s(R.string.settings_save_data_title), SettingsPage.AUDIO, listOf("save data", "mobile data", "metered", "low quality", "cellular")),
        SettingsSearchEntry(s(R.string.settings_prefer_tidal_aac_streaming_title), SettingsPage.AUDIO),
        SettingsSearchEntry(s(R.string.settings_prefer_cloud_copies_title), SettingsPage.AUDIO, listOf("dropbox", "onedrive", "google drive", "allowance", "own files")),
        SettingsSearchEntry(s(R.string.settings_download_quality_title), SettingsPage.AUDIO, listOf("format", "flac", "aac", "opus", "mp3")),
        SettingsSearchEntry(s(R.string.settings_flac_quality_title), SettingsPage.AUDIO, listOf("max", "hi res", "cd", "24 bit", "192")),
        SettingsSearchEntry(s(R.string.settings_auto_flac_upgrade_title), SettingsPage.AUDIO),
        SettingsSearchEntry(s(R.string.settings_tidal_aac_fallback_title), SettingsPage.AUDIO),
        SettingsSearchEntry(s(R.string.settings_lossy_fallback_title), SettingsPage.AUDIO, listOf("jiosaavn", "youtube")),
        SettingsSearchEntry(s(R.string.settings_youtube_quality_title), SettingsPage.AUDIO, listOf("opus", "bitrate")),
        SettingsSearchEntry(s(R.string.settings_hires_output_title), SettingsPage.AUDIO, listOf("usb", "dac", "dongle", "bit perfect", "bitperfect", "sample rate", "exclusive")),
        SettingsSearchEntry(s(R.string.settings_tuning_title), SettingsPage.AUDIO, listOf("432", "440", "444", "528", "pitch", "concert pitch", "a4", "hz", "hertz", "frequency", "baroque", "retune")),
        SettingsSearchEntry(s(R.string.settings_equalizer_title), SettingsPage.EQUALIZER, listOf("eq", "bass boost", "treble", "preset", "loudness", "normalization", "volume", "preamp")),
        // Lossless sources
        SettingsSearchEntry(s(R.string.settings_lossless_sources_title), SettingsPage.LOSSLESS_SOURCES, listOf("routing", "allowance", "daily limit", "quota", "tidal", "qobuz")),
        SettingsSearchEntry(s(R.string.settings_qobuz_account_title), SettingsPage.LOSSLESS_SOURCES, listOf("sign in", "login", "subscription")),
        SettingsSearchEntry(s(R.string.settings_supporter_offer), SettingsPage.LOSSLESS_SOURCES, listOf("supporter", "ko fi", "kofi", "unlock", "code", "donate")),
        // Add-ons (add-ons phase 4): the play order, each add-on's switch and page, Add from a link. The
        // listener's own Tidal server is on its Tidal row now, so the old field's words lead here.
        SettingsSearchEntry(s(R.string.settings_addons_title), SettingsPage.ADDONS, listOf("plugin", "plugins", "extension", "source", "sources", "eclipse", "bitchord", "tidal server", "relay", "official")),
        SettingsSearchEntry(s(R.string.settings_addons_order_section), SettingsPage.ADDONS, listOf("order", "priority", "first", "qobuz", "tidal", "drag")),
        SettingsSearchEntry(s(R.string.settings_addons_link_title), SettingsPage.ADDONS, listOf("add on", "link", "paste", "scan", "code", "share", "eclipse", "bitchord")),
        // Accounts & Sync
        SettingsSearchEntry("Spotify", SettingsPage.ACCOUNTS, listOf("connect", "sign in", "login")),
        SettingsSearchEntry("YouTube Music", SettingsPage.ACCOUNTS, listOf("google", "connect", "sign in", "login")),
        SettingsSearchEntry("Discord", SettingsPage.ACCOUNTS, listOf("rich presence", "status")),
        SettingsSearchEntry("Last.fm", SettingsPage.ACCOUNTS, listOf("scrobble", "love")),
        SettingsSearchEntry("ListenBrainz", SettingsPage.ACCOUNTS, listOf("scrobble", "musicbrainz")),
        SettingsSearchEntry(s(R.string.settings_search_sync_your_likes), SettingsPage.ACCOUNTS, listOf("heart", "liked songs", "mirror")),
        SettingsSearchEntry(s(R.string.settings_yt_sync_title), SettingsPage.ACCOUNTS, listOf("watch history", "recommendations")),
        SettingsSearchEntry(s(R.string.settings_cloud_section_title), SettingsPage.ACCOUNTS, listOf("dropbox", "onedrive", "google drive", "folder")),
        SettingsSearchEntry(s(R.string.settings_cloud_gdrive_backup_title), SettingsPage.ACCOUNTS, listOf("backup", "drive")),
        // Library & Storage
        SettingsSearchEntry(s(R.string.settings_storage_download_location_label), SettingsPage.LIBRARY, listOf("storage", "sd card", "folder", "external", "usb")),
        SettingsSearchEntry(s(R.string.settings_storage_folder_structure_label), SettingsPage.LIBRARY, listOf("artist", "album", "organize")),
        SettingsSearchEntry(s(R.string.settings_storage_move_library_title), SettingsPage.LIBRARY, listOf("sd card", "external", "move library")),
        SettingsSearchEntry(s(R.string.settings_storage_reorganize_title), SettingsPage.LIBRARY, listOf("organize", "folders")),
        SettingsSearchEntry(s(R.string.settings_storage_backup_title), SettingsPage.LIBRARY, listOf("restore", "export", "import")),
        SettingsSearchEntry(s(R.string.settings_send_computer_title), SettingsPage.LIBRARY, listOf("transfer", "usb", "pc", "desktop", "copy", "file transfer", "stash for desktop")),
        SettingsSearchEntry(s(R.string.settings_download_recommendations_title), SettingsPage.LIBRARY, listOf("run recommendations when", "wifi", "charging", "any network", "downloads")),
        SettingsSearchEntry(s(R.string.settings_stash_mixes_title), SettingsPage.LIBRARY, listOf("daily discover", "deep cuts", "first listen")),
        SettingsSearchEntry(s(R.string.settings_qobuz_discovery_title), SettingsPage.LIBRARY, listOf("new releases", "qobuz playlists", "top albums")),
        SettingsSearchEntry(s(R.string.settings_library_health_title), SettingsPage.LIBRARY, listOf("duplicates", "missing", "flac upgrade")),
        SettingsSearchEntry(s(R.string.settings_lyrics_recheck_title), SettingsPage.PLAYBACK, listOf("lyrics", "synced")),
        SettingsSearchEntry(s(R.string.settings_listening_history_title), SettingsPage.LIBRARY, listOf("plays", "stats", "import", "recap")),
        // Library & Storage › Your record's switch (its row is feature:record's; this is its name for search). Also on Daily
        // Discover's page, which search can't open.
        SettingsSearchEntry(s(R.string.settings_search_record_in_mixes), SettingsPage.LIBRARY, listOf("your record", "daily discover", "taste", "spotify history", "kept out", "mixes")),
        // Your Stash (Library & Storage › Your Stash): the link's page. Its Cloud and Backups rows only open Accounts & Sync
        // and Library & Storage, which are indexed above and below, so they aren't listed twice.
        SettingsSearchEntry(s(R.string.settings_your_stash_title), SettingsPage.YOUR_STASH, listOf("account", "profile", "devices", "web player", "browser", "computer", "sync", "encrypted", "privacy")),
        SettingsSearchEntry(s(R.string.settings_web_link_nav_title), SettingsPage.YOUR_STASH, listOf("link a browser", "web player", "browser", "qr", "scan", "pair", "computer")),
        SettingsSearchEntry(s(R.string.settings_your_stash_section_devices), SettingsPage.YOUR_STASH, listOf("linked devices", "rename", "remove", "last used", "this phone")),
        SettingsSearchEntry(s(R.string.settings_web_link_handoff_title), SettingsPage.YOUR_STASH, listOf("handoff", "continue", "web player")),
        SettingsSearchEntry(s(R.string.settings_mirror_section_title), SettingsPage.YOUR_STASH, listOf("mirror", "web player", "likes", "playlists")),
        SettingsSearchEntry(s(R.string.settings_web_link_send_library_title), SettingsPage.YOUR_STASH, listOf("web player", "export")),
        SettingsSearchEntry(s(R.string.settings_your_stash_section_supporter), SettingsPage.YOUR_STASH, listOf("ko fi", "kofi", "unlock", "donate")),
        SettingsSearchEntry(s(R.string.settings_your_stash_section_coming), SettingsPage.YOUR_STASH, listOf("passkey", "recovery", "nightly backup", "new phone", "restore")),
        SettingsSearchEntry(s(R.string.settings_web_link_action_unlink_everything), SettingsPage.YOUR_STASH, listOf("unlink", "disconnect", "web player")),
        SettingsSearchEntry(s(R.string.settings_cloud_folders_section_title), SettingsPage.LIBRARY, listOf("rescan", "dropbox", "onedrive")),
        SettingsSearchEntry(s(R.string.settings_storage_used_label), SettingsPage.LIBRARY, listOf("space", "size")),
        SettingsSearchEntry(s(R.string.settings_cache_limit_title), SettingsPage.LIBRARY, listOf("cache", "clear cache", "storage", "data", "offline", "replay", "streamed songs", "space")),
        // Appearance
        SettingsSearchEntry(s(R.string.settings_theme_section), SettingsPage.APPEARANCE, listOf("dark mode", "light mode", "night", "system")),
        SettingsSearchEntry(s(R.string.settings_amoled_title), SettingsPage.APPEARANCE, listOf("oled", "black", "dark")),
        SettingsSearchEntry(s(R.string.settings_album_colours_title), SettingsPage.APPEARANCE, listOf("colour", "color", "accent", "neutral", "dynamic", "album")),
        SettingsSearchEntry(s(R.string.settings_home_layout_section), SettingsPage.HOME_LAYOUT, listOf("sections", "order", "made for you", "radios", "community", "moods", "decades", "your listening")),
        SettingsSearchEntry(s(R.string.settings_home_show_liked_title), SettingsPage.HOME_LAYOUT),
        SettingsSearchEntry(s(R.string.settings_mix_rotation_title), SettingsPage.HOME_LAYOUT, listOf("rotate", "rotation", "shuffle", "made for you", "mood", "decades", "mixes")),
        SettingsSearchEntry(s(R.string.settings_unplayed_mixes_first_title), SettingsPage.HOME_LAYOUT, listOf("discover", "new", "rotation")),
        SettingsSearchEntry(s(R.string.settings_search_browse_title), SettingsPage.APPEARANCE, listOf("moods", "moments", "genres", "browse", "tiles", "search tab")),
        SettingsSearchEntry(s(R.string.settings_ui_scale_title), SettingsPage.APPEARANCE, listOf("display size", "text size", "font", "zoom", "bigger", "smaller")),
        SettingsSearchEntry(s(R.string.settings_ambient_motion_title), SettingsPage.APPEARANCE, listOf("now playing", "animation", "background", "battery", "ambient style")),
        SettingsSearchEntry(s(R.string.settings_open_stash_on_section), SettingsPage.APPEARANCE, listOf("start tab", "launch", "startup")),
        SettingsSearchEntry(s(R.string.settings_language_title), SettingsPage.APPEARANCE, listOf("locale", "translation", "translate")),
        // About & Help
        SettingsSearchEntry(s(R.string.settings_check_updates), SettingsPage.ABOUT, listOf("update", "version", "new version")),
        SettingsSearchEntry(s(R.string.settings_share_diagnostics_bundle), SettingsPage.ABOUT, listOf("logs", "bug", "report", "problem")),
        SettingsSearchEntry(s(R.string.settings_share_latest_crash), SettingsPage.ABOUT, listOf("crash", "bug")),
        SettingsSearchEntry(s(R.string.settings_license_label), SettingsPage.ABOUT, listOf("open source")),
        SettingsSearchEntry(s(R.string.settings_open_source_notices), SettingsPage.ABOUT, listOf("licenses", "licences", "third party", "signalsmith", "mit")),
        SettingsSearchEntry(s(R.string.settings_about_star), SettingsPage.ABOUT, listOf("star", "github", "source code", "repository")),
    )
}
