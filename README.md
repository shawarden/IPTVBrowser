# IPTV Browser (Android TV / Google TV)

Browse an IPTV playlist by **country**, **language**, **tag** (News, Kids, Lifestyle, ...) and **channel name**, see each channel's
**programme guide (EPG)**, and play streams full-screen.

## Build

Needs the Android SDK (`ANDROID_HOME` or `sdk.dir` in `local.properties`) and JDK 17+.

    cd IptvBrowser
    ./gradlew assembleDebug       # or open the folder in Android Studio
    adb install -r app/build/outputs/apk/debug/app-debug.apk

The Gradle wrapper is included (pinned to Gradle 8.9, which matches the Android Gradle Plugin
version used), so no system Gradle is needed. The debug APK is signed with the debug key
automatically, which is fine for sideloading.

Pure-logic unit tests (playlist parser, filtering, XMLTV time parsing): `./gradlew test`.

## Using it

Five panes, left to right: **Country**, **Language**, **Tags**, **Channels**, **Guide**. Only the pane you're
in is open. The closed filter panes are condensed into one slim column on the far left, with **C**, **L** and
**T** stacked vertically (each followed by how many entries are ticked, e.g. `C2`, and the open one
highlighted). While you're in the guide, the channel list also shrinks to a narrow name strip with the
current channel highlighted.

* **Filter panes (Country / Language / Tags)** are multi-select. Within a pane the ticked entries are
  OR-ed (Canada + France); the three panes are AND-ed. Counts in each pane reflect the other two.
  * **OK** ticks or unticks the entry. The "All ..." row at the top clears that pane (ticks and hidden entries).
  * **Double OK** (two quick presses) picks only that entry and moves to the next pane.
  * **Hold OK** hides the entry: channels that match it are filtered out, and the entry is shown greyed
    and struck through (`✕`). Hold OK again to un-hide it. Hiding wins over ticking, and a channel with
    several languages or tags is hidden if any of them is hidden (hide *French* and a channel offering
    English + French goes too). OK on a hidden entry un-hides and ticks it.
  * **→** moves on with what's ticked. If nothing is ticked or hidden, the entry under the cursor is used.
    From Tags, → moves to the channel list. **←** goes back a pane.
  * The C / L / T column shows the number ticked, and `−n` underneath for the number hidden.
  * The tags come from the playlist's own categories (iptv-org's `group-title`); channels with none
    are under "Untagged". Ticks and hidden entries are remembered between runs.
* Top: **Search** box filters by channel name (several words = all must match).
* **Channels**: single select only. **OK** plays (after a brief pause to see whether you press again),
  **double OK** toggles favourite, **hold OK** blocks the channel: it's hidden from every list and no
  longer counts in the Country / Language / Tags numbers. **→** goes to the guide, **←** back to the filters.
  Blocked channels are managed in **Settings > Blocked channels**: tick the ones to bring back, or
  unblock all. Blocking is by stream URL and survives playlist refreshes.
* **Guide**: channel details and upcoming programmes; focus a programme to read its description.
  Pressing **→** from a channel (the key is always consumed, so focus can't jump to the top-bar buttons) with no guide starts the lookup from the channel's country (see below).
  While it runs you'll see a progress bar, the guide URL, the current stage (connecting / downloading,
  MB so far / importing, programmes so far) and an elapsed-seconds counter. If it fails, the panel shows
  the full error in red: the problem, the exception chain, the HTTP status and any server message, and the
  URL. **Press OK on that box to retry.** The same error goes to logcat under the tag `IptvBrowser`.
  **←** returns to the channel list.
* **Favourites** button shows only starred channels.
* In the player: **Up/Down** (or channel +/-) change channel within the list you were browsing,
  **OK** shows the banner with now/next programmes, **Back** closes it / exits.
  **←/→** (or the remote's Captions key) opens the **Subtitles** menu: Off plus every subtitle track the
  stream offers (closed captions, WebVTT, DVB, ...); **Audio…** in that dialog switches to the audio-track
  list (the Audio key on remotes that have one opens it directly). Your subtitle and audio-language choice
  is remembered and applied to other channels that have a matching track. The banner shows whether the
  current stream has subtitles and which one is on. Streams that carry no subtitle track (many don't), or
  whose captions aren't declared in the stream, will show none. Subtitle size and style follow the Android
  TV caption settings (Settings > Accessibility > Captions).

## Data sources

* Playlist: default `https://iptv-org.github.io/iptv/index.m3u`. Change it in Settings to any M3U
  (for example one of the iptv-org per-country or per-language playlists, or your own).
* Settings has **Hide geo-blocked channels**: it hides streams the playlist labels as geo-blocked
  (iptv-org appends `[Geo-blocked]` to the channel name). Streams that are restricted but not
  labelled can't be detected, so a few may still fail to play.
* Country / language: from the playlist where present (`tvg-id` suffix such as `.uk`, `tvg-country`,
  `tvg-language`), enriched from the iptv-org API (`channels.json`, `feeds.json`, `countries.json`,
  `languages.json`) when "Add country and language data" is on. Adult channels are hidden by default.
* Guide (EPG): standard **XMLTV**, plain or `.gz`. Set the URL in Settings, or leave it empty to use
  the `url-tvg` address from the playlist header if it has one. The guide is streamed into a local
  database (only channels in your playlist, next ~72 hours) and refreshed every 6 hours.
  Programmes are matched to channels by `tvg-id` first, then by channel name.
  Repeated entries (the same start time and title listed more than once, which some guide files do) are
  shown once, keeping the copy with the fuller description.

### Automatic guide lookup

iptv-org does not publish ready-made guide files (its guide project is a grabber you run yourself, and
its `guides.json` only names the scraper site for each channel), so the app can't fetch "the iptv-org
guide" for a channel. Instead it uses a **per-country guide URL template** (Settings): `{cc}` is replaced
by the channel's country code (`UK` becomes `gb`). The default is the third-party
`https://iptv-epg.org/files/epg-{cc}.xml` (IPTV-EPG.org, one XMLTV file per country, listed as updated
about hourly). Clear the field to turn the lookup off, or point it at any other provider with one XMLTV
file per country.

When a channel has no guide, moving right into the guide panel downloads that country's file and
streams it into the local database. By default (Settings: **Guide lookup loads only the selected
channel**) only that channel's programmes are kept, so a country with 20,000+ channels (the US) uses next
to no memory or database space. Downloaded guide files are **kept** (one per country) and reused, so channels that haven't loaded a guide
yet just search the saved file instead of downloading again. Settings has the **total size limit** for saved
guide files (default 500 MB, empty or 0 = unlimited), the **hours to keep** a file before downloading it
again (default 12), and a button to delete them. When the size limit is passed the oldest files go first. Programmes are matched by `tvg-id` first and then by
channel name. Turn the setting off to keep every playlist channel of the country at once (one download
fills in the whole country); that mode is only used for countries with 3,000 channels or fewer, and bigger
ones always go channel by channel. Lookups are re-done once the saved file passes its keep time (5 minutes after a failure). The
download size limit is in Settings (default 400 MB; empty or 0 = unlimited) and Settings also shows free
storage and how much this app is using; a file is refused up front if its announced size is over the limit
or won't fit in the free space. A guide
file over the limit is refused, and out-of-memory or other unexpected errors are shown in the guide panel
rather than crashing the app.

Caveats: IPTV-EPG.org is not part of iptv-org and I couldn't confirm its channel-id scheme or terms of
use, so how many channels match depends on name matching. A full guide set in Settings
("Programme guide URL") still works as before; refreshing it replaces anything fetched per channel,
which is simply looked up again on demand.
