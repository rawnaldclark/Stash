package com.stash.feature.settings

import android.content.Context
import com.stash.core.ui.components.isTv
import com.stash.feature.settings.components.SettingsKey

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
    /** The row search lands on: the page scrolls to the row that carries this key ([settingsTarget]). */
    val key: SettingsKey? = null,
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
 * this build), and none of the rows that aren't on their page now ([hidden]), so a result never leads nowhere.
 */
internal fun searchableIndex(
    index: List<SettingsSearchEntry>,
    yourStash: Boolean,
    hidden: Set<SettingsKey> = emptySet(),
): List<SettingsSearchEntry> = index.filter { (yourStash || it.page != SettingsPage.YOUR_STASH) && it.key !in hidden }

/**
 * The cloud settings with no row to land on: all of them in a build without cloud storage ([available] false), and until an
 * account is connected ([connected]) everything but Cloud storage itself, where one is. The backup switch is on the card of
 * a Google Drive that is signed in ([driveSignedIn]).
 */
internal fun hiddenCloudSettings(available: Boolean, connected: Boolean, driveSignedIn: Boolean): Set<SettingsKey> = buildSet {
    if (!available) add(SettingsKey.CLOUD_STORAGE)
    if (!available || !connected) {
        add(SettingsKey.PREFER_CLOUD_COPIES)
        add(SettingsKey.CLOUD_FOLDERS)
    }
    if (!available || !driveSignedIn) add(SettingsKey.GDRIVE_BACKUP)
}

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
    // Not on a TV, which has no bottom bar to put in order.
    .filterNot { it.key == SettingsKey.NAV_ORDER && context.isTv() }

/** [settingsSearchIndex] with the string lookup handed in ([s]: a string resource id to its text), for the unit test. */
internal fun settingsSearchIndex(s: (Int) -> String): List<SettingsSearchEntry> {
    return listOf(
        // Playback
        SettingsSearchEntry(s(R.string.settings_stream_on_cellular_title), SettingsPage.PLAYBACK, listOf("mobile data", "5g", "lte"), key = SettingsKey.STREAM_ON_CELLULAR),
        // The mode's names before 2026-11-01 stay findable: "stream only", "download mode".
        SettingsSearchEntry(s(R.string.settings_search_online_or_offline), SettingsPage.PLAYBACK, listOf("stream only", "download mode", "mode"), key = SettingsKey.ONLINE_OR_OFFLINE),
        SettingsSearchEntry(s(R.string.settings_song_tap_radio_title), SettingsPage.PLAYBACK, listOf("song radio", "all songs", "home", "search", "popular tracks"), key = SettingsKey.SONG_TAP_RADIO),
        SettingsSearchEntry(s(R.string.settings_autoplay_radio_title), SettingsPage.PLAYBACK, listOf("endless", "keep playing", "continue"), key = SettingsKey.AUTOPLAY_RADIO),
        SettingsSearchEntry(s(R.string.settings_radio_start_at_once_title), SettingsPage.PLAYBACK, listOf("one tap", "skip", "radio sheet", "quick", "instant", "default radio"), key = SettingsKey.RADIO_START_AT_ONCE),
        SettingsSearchEntry(s(R.string.settings_radio_reach_title), SettingsPage.PLAYBACK, listOf("depth", "close", "mixed", "far out", "deep cuts", "discovery"), key = SettingsKey.RADIO_REACH),
        SettingsSearchEntry(s(R.string.settings_crossfade_title), SettingsPage.PLAYBACK, listOf("fade", "gapless", "transition"), key = SettingsKey.CROSSFADE),
        SettingsSearchEntry(s(R.string.settings_other_app_sound_title), SettingsPage.PLAYBACK, listOf("duck", "ducking", "maps", "navigation", "directions", "notification", "call", "audio focus", "lower volume", "interrupt", "mix"), key = SettingsKey.OTHER_APP_SOUND),
        SettingsSearchEntry(s(R.string.settings_headphone_resume_on_reconnect_title), SettingsPage.PLAYBACK, listOf("bluetooth", "earbuds", "unplug", "auto play", "dac"), key = SettingsKey.HEADPHONE_RESUME),
        SettingsSearchEntry(s(R.string.settings_lyrics_section), SettingsPage.PLAYBACK, listOf("lrc", "synced", "karaoke", "apple music"), key = SettingsKey.LYRICS),
        SettingsSearchEntry(s(R.string.settings_search_battery_saver), SettingsPage.PLAYBACK, listOf("power saving", "animations", "prefetch"), key = SettingsKey.BATTERY_SAVER),
        // Audio & Quality
        SettingsSearchEntry(s(R.string.settings_lossless_title), SettingsPage.AUDIO, listOf("flac", "hifi", "hi res", "quality", "youtube", "lossy"), key = SettingsKey.LOSSLESS),
        SettingsSearchEntry(s(R.string.settings_streaming_on_wifi_title), SettingsPage.AUDIO, listOf("quality", "bitrate"), key = SettingsKey.STREAMING_ON_WIFI),
        SettingsSearchEntry(s(R.string.settings_streaming_on_cellular_title), SettingsPage.AUDIO, listOf("quality", "mobile data"), key = SettingsKey.STREAMING_ON_CELLULAR),
        SettingsSearchEntry(s(R.string.settings_save_data_title), SettingsPage.AUDIO, listOf("save data", "mobile data", "metered", "low quality", "cellular"), key = SettingsKey.SAVE_DATA),
        SettingsSearchEntry(s(R.string.settings_prefer_tidal_aac_streaming_title), SettingsPage.AUDIO, key = SettingsKey.PREFER_TIDAL_AAC),
        SettingsSearchEntry(s(R.string.settings_prefer_cloud_copies_title), SettingsPage.AUDIO, listOf("dropbox", "onedrive", "google drive", "allowance", "own files"), key = SettingsKey.PREFER_CLOUD_COPIES),
        SettingsSearchEntry(s(R.string.settings_play_own_files_first_title), SettingsPage.AUDIO, listOf("local", "on this device", "folder", "mp3", "flac", "data"), key = SettingsKey.PLAY_OWN_FILES),
        SettingsSearchEntry(s(R.string.settings_download_quality_title), SettingsPage.AUDIO, listOf("format", "flac", "aac", "opus", "mp3"), key = SettingsKey.DOWNLOAD_QUALITY),
        SettingsSearchEntry(s(R.string.settings_flac_quality_title), SettingsPage.AUDIO, listOf("max", "hi res", "cd", "24 bit", "192", "96", "48", "44.1", "khz", "sample rate", "dac"), key = SettingsKey.FLAC_QUALITY),
        SettingsSearchEntry(s(R.string.settings_auto_flac_upgrade_title), SettingsPage.AUDIO, key = SettingsKey.AUTO_FLAC_UPGRADE),
        SettingsSearchEntry(s(R.string.settings_tidal_aac_fallback_title), SettingsPage.AUDIO, key = SettingsKey.TIDAL_AAC_FALLBACK),
        SettingsSearchEntry(s(R.string.settings_lossy_fallback_title), SettingsPage.AUDIO, listOf("jiosaavn", "youtube"), key = SettingsKey.LOSSY_FALLBACK),
        SettingsSearchEntry(s(R.string.settings_youtube_quality_title), SettingsPage.AUDIO, listOf("opus", "bitrate"), key = SettingsKey.YOUTUBE_QUALITY),
        SettingsSearchEntry(s(R.string.settings_hires_output_title), SettingsPage.AUDIO, listOf("usb", "dac", "dongle", "bit perfect", "bitperfect", "sample rate", "exclusive"), key = SettingsKey.HIRES_OUTPUT),
        SettingsSearchEntry(s(R.string.settings_bluetooth_codec_title), SettingsPage.AUDIO, listOf("ldac", "aac", "aptx", "sbc", "headphones", "earbuds"), key = SettingsKey.BLUETOOTH_CODEC),
        SettingsSearchEntry(s(R.string.settings_tuning_title), SettingsPage.AUDIO, listOf("432", "440", "444", "528", "pitch", "concert pitch", "a4", "hz", "hertz", "frequency", "baroque", "retune"), key = SettingsKey.TUNING),
        SettingsSearchEntry(s(R.string.settings_equalizer_title), SettingsPage.EQUALIZER, listOf("eq", "sound", "bass", "bass boost", "treble", "look", "preset", "curve", "compare"), key = SettingsKey.EQUALIZER),
        SettingsSearchEntry(s(R.string.sound_boost), SettingsPage.AUDIO, listOf("volume", "loud", "louder", "quiet", "amplify", "amplifier", "gain", "preamp", "max", "speaker", "song volume", "each song", "per song"), key = SettingsKey.VOLUME_BOOST),
        SettingsSearchEntry(s(R.string.settings_loudness_title), SettingsPage.AUDIO, listOf("loudness", "normalization", "normalisation", "volume", "replaygain", "level"), key = SettingsKey.LOUDNESS),
        SettingsSearchEntry(s(R.string.settings_stream_loudness_title), SettingsPage.AUDIO, listOf("loudness", "normalization", "normalisation", "volume", "replaygain", "level", "stream", "streaming"), key = SettingsKey.STREAM_LOUDNESS),
        // Lossless sources
        SettingsSearchEntry(s(R.string.settings_lossless_sources_title), SettingsPage.LOSSLESS_SOURCES, listOf("routing", "allowance", "daily limit", "quota", "tidal", "qobuz"), key = SettingsKey.LOSSLESS_SOURCES),
        SettingsSearchEntry(s(R.string.tidal_app_row), SettingsPage.AUDIO, listOf("tidal", "own account", "subscription", "login", "sign in", "flac"), key = SettingsKey.TIDAL_APP),
        SettingsSearchEntry(s(R.string.settings_qobuz_account_title), SettingsPage.LOSSLESS_SOURCES, listOf("sign in", "login", "subscription"), key = SettingsKey.QOBUZ_ACCOUNT),
        SettingsSearchEntry(s(R.string.settings_supporter_offer), SettingsPage.LOSSLESS_SOURCES, listOf("supporter", "ko fi", "kofi", "unlock", "code", "donate"), key = SettingsKey.SUPPORTER_OFFER),
        // Add-ons (add-ons phase 4): the play order, each add-on's switch and page, Add from a link. The
        // listener's own Tidal server is on its Tidal row now, so the old field's words lead here.
        SettingsSearchEntry(s(R.string.settings_addons_title), SettingsPage.ADDONS, listOf("plugin", "plugins", "extension", "source", "sources", "eclipse", "bitchord", "tidal server", "relay", "official"), key = SettingsKey.ADDONS),
        SettingsSearchEntry(s(R.string.settings_addons_order_section), SettingsPage.ADDONS, listOf("order", "priority", "first", "qobuz", "tidal", "drag"), key = SettingsKey.ADDONS_ORDER),
        SettingsSearchEntry(s(R.string.settings_addons_link_title), SettingsPage.ADDONS, listOf("add on", "link", "paste", "scan", "code", "share", "eclipse", "bitchord"), key = SettingsKey.ADDONS_LINK),
        // Accounts & Sync
        SettingsSearchEntry("Spotify", SettingsPage.ACCOUNTS, listOf("connect", "sign in", "login"), key = SettingsKey.SPOTIFY),
        SettingsSearchEntry("YouTube Music", SettingsPage.ACCOUNTS, listOf("google", "connect", "sign in", "login"), key = SettingsKey.YOUTUBE_MUSIC),
        SettingsSearchEntry("Discord", SettingsPage.ACCOUNTS, listOf("rich presence", "status"), key = SettingsKey.DISCORD),
        SettingsSearchEntry("Last.fm", SettingsPage.ACCOUNTS, listOf("scrobble", "love"), key = SettingsKey.LASTFM),
        SettingsSearchEntry("ListenBrainz", SettingsPage.ACCOUNTS, listOf("scrobble", "musicbrainz"), key = SettingsKey.LISTENBRAINZ),
        SettingsSearchEntry(s(R.string.settings_search_sync_your_likes), SettingsPage.ACCOUNTS, listOf("heart", "liked songs", "mirror"), key = SettingsKey.SYNC_LIKES),
        SettingsSearchEntry(s(R.string.settings_yt_sync_title), SettingsPage.ACCOUNTS, listOf("watch history", "recommendations"), key = SettingsKey.YT_SYNC),
        SettingsSearchEntry(s(R.string.settings_cloud_section_title), SettingsPage.ACCOUNTS, listOf("dropbox", "onedrive", "google drive", "folder"), key = SettingsKey.CLOUD_STORAGE),
        SettingsSearchEntry(s(R.string.settings_cloud_gdrive_backup_title), SettingsPage.ACCOUNTS, listOf("backup", "drive"), key = SettingsKey.GDRIVE_BACKUP),
        // Library & Storage
        SettingsSearchEntry(s(R.string.settings_storage_download_location_label), SettingsPage.LIBRARY, listOf("storage", "sd card", "folder", "external", "usb"), key = SettingsKey.DOWNLOAD_LOCATION),
        SettingsSearchEntry(s(R.string.settings_storage_folder_structure_label), SettingsPage.LIBRARY, listOf("artist", "album", "organize"), key = SettingsKey.FOLDER_STRUCTURE),
        SettingsSearchEntry(s(R.string.settings_storage_move_library_title), SettingsPage.LIBRARY, listOf("sd card", "external", "move library"), key = SettingsKey.MOVE_LIBRARY),
        SettingsSearchEntry(s(R.string.settings_storage_reorganize_title), SettingsPage.LIBRARY, listOf("organize", "folders"), key = SettingsKey.REORGANIZE),
        SettingsSearchEntry(s(R.string.settings_storage_backup_title), SettingsPage.LIBRARY, listOf("restore", "export", "import"), key = SettingsKey.BACKUP),
        SettingsSearchEntry(s(R.string.settings_auto_backup_title), SettingsPage.LIBRARY, listOf("schedule", "scheduled", "every day", "daily", "weekly", "folder", "restore"), key = SettingsKey.AUTO_BACKUP),
        SettingsSearchEntry(s(R.string.settings_send_computer_title), SettingsPage.LIBRARY, listOf("transfer", "usb", "pc", "desktop", "copy", "file transfer", "stash for desktop"), key = SettingsKey.SEND_TO_COMPUTER),
        SettingsSearchEntry(s(R.string.settings_download_recommendations_title), SettingsPage.LIBRARY, listOf("run recommendations when", "wifi", "charging", "any network", "downloads"), key = SettingsKey.DOWNLOAD_RECOMMENDATIONS),
        SettingsSearchEntry(s(R.string.settings_stash_mixes_title), SettingsPage.LIBRARY, listOf("daily discover", "deep cuts", "first listen"), key = SettingsKey.STASH_MIXES),
        SettingsSearchEntry(s(R.string.settings_stash_bot_title), SettingsPage.LIBRARY, listOf("ai", "claude", "anthropic", "made for you", "playlists", "privacy", "turn off"), key = SettingsKey.STASH_BOT),
        SettingsSearchEntry(s(R.string.settings_qobuz_discovery_title), SettingsPage.LIBRARY, listOf("new releases", "qobuz playlists", "top albums"), key = SettingsKey.QOBUZ_DISCOVERY),
        SettingsSearchEntry(s(R.string.settings_library_health_title), SettingsPage.LIBRARY, listOf("duplicates", "missing", "flac upgrade"), key = SettingsKey.LIBRARY_HEALTH),
        SettingsSearchEntry(s(R.string.settings_lyrics_recheck_title), SettingsPage.PLAYBACK, listOf("lyrics", "synced"), key = SettingsKey.LYRICS_RECHECK),
        SettingsSearchEntry(s(R.string.settings_lyrics_translate_title), SettingsPage.PLAYBACK, listOf("translation", "translator", "language", "firefox", "foreign"), key = SettingsKey.LYRICS_TRANSLATE),
        SettingsSearchEntry(s(R.string.settings_listening_history_title), SettingsPage.LIBRARY, listOf("plays", "stats", "import", "recap"), key = SettingsKey.LISTENING_HISTORY),
        // Library & Storage › Your record's switch (its row is feature:record's; this is its name for search). Also on Daily
        // Discover's page, which search can't open.
        SettingsSearchEntry(s(R.string.settings_search_record_in_mixes), SettingsPage.LIBRARY, listOf("your record", "daily discover", "taste", "spotify history", "kept out", "mixes"), key = SettingsKey.RECORD_IN_MIXES),
        // Your Stash (Library & Storage › Your Stash): the link's page. Its Cloud and Backups rows only open Accounts & Sync
        // and Library & Storage, which are indexed above and below, so they aren't listed twice.
        SettingsSearchEntry(s(R.string.settings_your_stash_title), SettingsPage.YOUR_STASH, listOf("account", "profile", "devices", "web player", "browser", "computer", "sync", "encrypted", "privacy"), key = SettingsKey.YOUR_STASH),
        SettingsSearchEntry(s(R.string.settings_web_link_nav_title), SettingsPage.YOUR_STASH, listOf("link a browser", "web player", "browser", "qr", "scan", "pair", "computer"), key = SettingsKey.WEB_LINK),
        SettingsSearchEntry(s(R.string.settings_your_stash_section_devices), SettingsPage.YOUR_STASH, listOf("linked devices", "rename", "remove", "last used", "this phone"), key = SettingsKey.YS_DEVICES),
        SettingsSearchEntry(s(R.string.settings_web_link_handoff_title), SettingsPage.YOUR_STASH, listOf("handoff", "continue", "web player"), key = SettingsKey.YS_HANDOFF),
        SettingsSearchEntry(s(R.string.settings_mirror_section_title), SettingsPage.YOUR_STASH, listOf("mirror", "web player", "likes", "playlists"), key = SettingsKey.YS_MIRROR),
        SettingsSearchEntry(s(R.string.settings_account_likes_external_title), SettingsPage.YOUR_STASH, listOf("likes", "spotify", "youtube", "account", "liked songs", "mirror"), key = SettingsKey.YS_ACCOUNT_LIKES),
        SettingsSearchEntry(s(R.string.settings_web_link_send_library_title), SettingsPage.YOUR_STASH, listOf("web player", "export"), key = SettingsKey.YS_SEND_LIBRARY),
        SettingsSearchEntry(s(R.string.settings_your_stash_section_supporter), SettingsPage.YOUR_STASH, listOf("ko fi", "kofi", "unlock", "donate"), key = SettingsKey.YS_SUPPORTER),
        SettingsSearchEntry(s(R.string.settings_your_stash_section_coming), SettingsPage.YOUR_STASH, listOf("passkey", "recovery", "nightly backup", "new phone", "restore"), key = SettingsKey.YS_COMING),
        SettingsSearchEntry(s(R.string.settings_web_link_action_unlink_everything), SettingsPage.YOUR_STASH, listOf("unlink", "disconnect", "web player"), key = SettingsKey.YS_UNLINK),
        SettingsSearchEntry(s(R.string.settings_cloud_folders_section_title), SettingsPage.LIBRARY, listOf("rescan", "dropbox", "onedrive"), key = SettingsKey.CLOUD_FOLDERS),
        SettingsSearchEntry(s(R.string.settings_storage_used_label), SettingsPage.LIBRARY, listOf("space", "size"), key = SettingsKey.STORAGE_USED),
        SettingsSearchEntry(s(R.string.shrink_title), SettingsPage.LIBRARY, listOf("storage", "space", "smaller", "compress", "convert", "flac", "opus", "free up", "hi-res", "khz", "dac"), key = SettingsKey.SHRINK_LIBRARY),
        SettingsSearchEntry(s(R.string.settings_cache_limit_title), SettingsPage.LIBRARY, listOf("cache", "clear cache", "storage", "data", "offline", "replay", "streamed songs", "space"), key = SettingsKey.CACHE_LIMIT),
        // Appearance
        SettingsSearchEntry(s(R.string.settings_theme_section), SettingsPage.APPEARANCE, listOf("dark mode", "light mode", "night", "system"), key = SettingsKey.THEME),
        SettingsSearchEntry(s(R.string.settings_amoled_title), SettingsPage.APPEARANCE, listOf("oled", "black", "dark"), key = SettingsKey.AMOLED),
        SettingsSearchEntry(s(R.string.settings_album_colours_title), SettingsPage.APPEARANCE, listOf("colour", "color", "accent", "neutral", "dynamic", "album"), key = SettingsKey.ALBUM_COLOURS),
        SettingsSearchEntry(s(R.string.settings_home_layout_section), SettingsPage.HOME_LAYOUT, listOf("sections", "order", "made for you", "radios", "community", "moods", "decades", "your listening"), key = SettingsKey.HOME_LAYOUT),
        SettingsSearchEntry(s(R.string.settings_home_show_liked_title), SettingsPage.HOME_LAYOUT, key = SettingsKey.HOME_SHOW_LIKED),
        SettingsSearchEntry(s(R.string.settings_mix_rotation_title), SettingsPage.HOME_LAYOUT, listOf("rotate", "rotation", "shuffle", "made for you", "mood", "decades", "mixes"), key = SettingsKey.MIX_ROTATION),
        SettingsSearchEntry(s(R.string.settings_unplayed_mixes_first_title), SettingsPage.HOME_LAYOUT, listOf("discover", "new", "rotation"), key = SettingsKey.UNPLAYED_MIXES_FIRST),
        SettingsSearchEntry(s(R.string.settings_search_browse_title), SettingsPage.APPEARANCE, listOf("moods", "moments", "genres", "browse", "tiles", "search tab"), key = SettingsKey.SEARCH_BROWSE),
        SettingsSearchEntry(s(R.string.settings_ui_scale_title), SettingsPage.APPEARANCE, listOf("display size", "text size", "font", "zoom", "bigger", "smaller"), key = SettingsKey.UI_SCALE),
        SettingsSearchEntry(s(R.string.settings_ambient_motion_title), SettingsPage.APPEARANCE, listOf("now playing", "animation", "background", "battery", "ambient style"), key = SettingsKey.AMBIENT_MOTION),
        SettingsSearchEntry(s(R.string.settings_cover_animation_title), SettingsPage.APPEARANCE, listOf("transition", "album art", "now playing", "slide", "flip", "cube", "fade"), key = SettingsKey.COVER_ANIMATION),
        SettingsSearchEntry(s(R.string.settings_nav_order_section), SettingsPage.APPEARANCE, listOf("bottom bar", "tabs", "reorder", "order", "buttons"), key = SettingsKey.NAV_ORDER),
        SettingsSearchEntry(s(R.string.settings_open_stash_on_section), SettingsPage.APPEARANCE, listOf("start tab", "launch", "startup"), key = SettingsKey.OPEN_STASH_ON),
        SettingsSearchEntry(s(R.string.settings_language_title), SettingsPage.APPEARANCE, listOf("locale", "translation", "translate"), key = SettingsKey.LANGUAGE),
        // About & Help
        SettingsSearchEntry(s(R.string.settings_check_updates), SettingsPage.ABOUT, listOf("update", "version", "new version"), key = SettingsKey.CHECK_UPDATES),
        SettingsSearchEntry(s(R.string.settings_share_diagnostics_bundle), SettingsPage.ABOUT, listOf("logs", "bug", "report", "problem"), key = SettingsKey.DIAGNOSTICS),
        SettingsSearchEntry(s(R.string.settings_share_latest_crash), SettingsPage.ABOUT, listOf("crash", "bug"), key = SettingsKey.LATEST_CRASH),
        SettingsSearchEntry(s(R.string.settings_license_label), SettingsPage.ABOUT, listOf("open source"), key = SettingsKey.LICENSE),
        SettingsSearchEntry(s(R.string.settings_open_source_notices), SettingsPage.ABOUT, listOf("licenses", "licences", "third party", "signalsmith", "mit", "ffmpeg", "gpl", "jellyfin", "mozilla", "bergamot", "mpl"), key = SettingsKey.OPEN_SOURCE_NOTICES),
        SettingsSearchEntry(s(R.string.settings_about_star), SettingsPage.ABOUT, listOf("star", "github", "source code", "repository"), key = SettingsKey.ABOUT_STAR),
    )
}
