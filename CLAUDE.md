# CLAUDE.md — Immich TV

Android TV client for Immich (Kotlin, Leanback 1.2, minSdk 24, target 35). Personal fork of
giejay's Immich-Android-TV, now independent (see `NOTICE.md`, `README.md`). GPL-3.0; the viewer
module `mediaslider/` is Apache-2.0 (descends from Zeuskartik/MediaSliderView via giejay).

## Identity and build
- `applicationId` **javipas.android.tv.immich** (debug adds `.debug`). The Kotlin **namespace stays
  `nl.giejay.android.tv.immich`** (do not rename packages in code; components are therefore written
  `javipas.android.tv.immich/nl.giejay.android.tv.immich.X`, e.g. the screensaver in the README and
  `res/xml/screensaver.xml`, with a `src/debug` override for the `.debug` id).
- **No Firebase / Crashlytics / google-services.json** anymore. Release logs go to logcat only
  (`ImmichApplication.ReleaseTree`). `okio` is declared explicitly.
- Secrets are git-ignored: `app/src/main/res/values/strings_other.xml` (host, api key, auth url;
  template in `app/strings_other.xml.example`) and `local.properties` (SDK + release signing).
  CI (`.github/workflows`) writes `strings_other.xml` from a secret; `compile-check.yml` uses a
  placeholder. Never commit keys.
- Build: `./gradlew assembleDebug` → `app/build/outputs/apk/debug/ImmichTV-<version>.apk`.
- The viewer is a git submodule: `mediaslider/` = github.com/picajoso/MediaSliderView, branch
  `immich-tv`. Change the viewer there first (commit + push), then commit the new pointer here.
  The branch `old-favorites-work` in that repo keeps an older unmerged favourites-sync attempt.

## Working on the real TV (what worked)
- **Connecting to a TV over Wi-Fi (adb):**
  1. On the TV: Developer options › Wireless debugging › "Pair device with pairing code". Keep that
     screen open; it shows an IP:port and a 6-digit code, and both expire when it closes.
  2. `adb pair <ip:port> <code>` (once per computer). If it answers "protocol fault", run
     `adb kill-server && adb start-server` and retry.
  3. The debugging port on the main screen is a different one: find it with `adb mdns services`
     (`_adb-tls-connect._tcp`) and run `adb connect <ip:port>`. Check with `adb devices` that it says
     `device` (not `unauthorized` or `offline`).
  4. Fire TV (Android-based, not Google TV): enable ADB debugging in Developer options and accept
     "Always allow" on the TV when prompted. Its debugging port is not always advertised; if it is
     not in `adb mdns services`, check the TV's network IP in its settings.
  5. Install: `adb -s <ip:port> install -r <file.apk>`; check with `adb -s <ip:port> shell pm list packages`.
  Device addresses and serials change and belong to the machine, not the repo: keep them in
  `DEVICES.local.md` (git-ignored).
  Screens: `adb -s <ip:port> exec-out screencap -p`. Keys: `adb shell input keyevent KEYCODE_DPAD_*`;
  text: `adb shell input text`.
- **Virtual keyboards on all devices (including Fire TV and onn 4K Plus):** after
  `adb shell input text`, do not press Enter (66) or the
  centre/OK button (23) while a character key is selected: it inserts that extra character.
  Finish with the virtual keyboard's acceptance button (e.g. "Siguiente"), navigating to it or
  tapping its current on-screen bounds. It can advance directly to the next field. Verify the
  final field values before submitting; avoid printing API keys in verification output.
- Density 320 on a 1080p TV → **1 mockup px = 0.5 dp**.
- Switch style without the UI: edit `ui_style` (`APPLE` | `GOOGLE_TV`) in the debug app's shared
  prefs with `run-as javipas.android.tv.immich.debug`, then restart the app. Locale:
  `adb shell cmd locale set-app-locales <pkg> --locales en-US` (empty string to reset).
- uiautomator dumps give real view bounds and the focused view (bounds in `uiautomator dump`
  ignore translations).
- The Immich test server runs 3.x; see "Server compatibility". Do not press the delete key
  (183) in the viewer while testing: it really trashes the photo.

## Design source
`docs/redesign/`: `SPEC.md` (tokens/behaviour), `HANDOFF.md` (on-device loop), `reference/*.jpg`
(target screens, 1920x1080), `source/*.dc.html` (exact CSS values, px at 1080p). Apple references
exist for screens 1–7 only; Apple screens 8–16 = Google TV layout + Apple tokens.

## Two interface styles
`UiStyle` pref (Settings › View settings › Interface style, default Apple). Everything visual reads
`UiStyleProvider.current()` (`ui/UiStyleProvider.kt`): `UiTokens` (colors, radii, gaps, focus scale,
title sizes…), fonts (`UiFonts`: Inter / Outfit as downloadable fonts, sans-serif fallback),
`viewerStyle()` for the viewer. Changing the style recreates `MainActivity`.
- **Menu** (`home/HomeFragment`, `ImmichRowPresenter`, `SectionHeaderPresenter`): Leanback
  `BrowseSupportFragment` headers restyled in `styleHeaders()`. Apple: labelled groups (Library /
  Collections), accent icons, Photos counter, translucent selected row. Google TV: flat list,
  profile row (name from `/users/me`), white pill that hugs its content, Photos counter too.
  Settings is pinned at the bottom with an empty `SpacerRow`. In **both** styles the menu **pushes**
  the content aside (Leanback margin) and hides when focus enters the content; an edge tab hints
  that ← reopens it. Entries live in `HomeFragment.APPLE_GROUPS/GOOGLE_GROUPS` and `HEADERS`;
  Seasonal, Folders and Recent were **removed from the menu** (code kept: `SeasonalFragment`,
  `FolderFragment`, `RecentAssetsFragment`).
- **Photo grids** (`shared/fragment/VerticalCardGridFragment`, `GenericAssetFragment`,
  `card/PhotoGridLayout`, `PhotoTilePresenter`): used by Photos, Random, Favorites, month view and
  album details when `gridTitle != null`. Header = (breadcrumb +) title, optional action
  (`setHeaderAction`, e.g. Shuffle / Slideshow + count) and the date·place pill of the focused photo.
  Column count follows the width actually visible (menu shown/hidden); grids opened outside the
  browse (month view, album details) are "standalone": own header geometry, no menu. The header
  action only becomes focusable after the grid had focus once (otherwise it steals the initial
  focus); UP on the first row reaches it.
- **Albums** (`album/AlbumsHeroFragment`): Apple → `AppleAlbumsView` (latest album as fixed hero,
  "My Albums" / "Shared Albums" rows); Google TV → hero follows the focused album + one card row.
  **Album details** = standard photo grid with breadcrumb "Albums".
- **Timeline** (`assets/TimelineOverviewFragment`): years column + 4×3 months with one cover each;
  RIGHT/LEFT between the columns is handled by key listeners (single-column Leanback grids do not
  let focus out sideways). Month view = `TimelineFragment` (breadcrumb, prev/next month buttons).
- **People**, **On this day** (`onthisday`, `assets/PhotoRowsFragment`: one row of tiles per year),
  **Edit** menu, **Settings** (two-pane, `settings/SettingsFragment`; old Leanback preference
  screens remain underneath for the actual options).
- **Viewer** (`mediaslider/…/ViewerOverlay.kt`, `ViewerStyle.kt`, `MediaSliderView.kt`): info pill
  (bottom centre, fades after 3 s), info panel on ↓/Info (photo re-laid out to the left, rounded in
  Google TV), buttons Favourite / Start slideshow (focused button is the filled one).
  `MediaSliderConfiguration.autoStartSlideshow` opens the viewer already playing.
- Text ignores the system font scale (`MainActivity.attachBaseContext` forces 1.0) so layouts match
  the 1080p designs.

## Data and caching
- `shared/cache/SwrCache`: stale-while-revalidate on disk (`cacheDir/swr`, per server, dates as
  epoch). **Albums**: cached list shown at once; `/albums` is called with `If-None-Match` (the
  server answers 304, ~10 MB saved with 7k albums); the shared call follows in the background.
  **People** (+ stored photo counts), **Timeline** (buckets, covers re-asked only when a month's
  count changed), **Favorites** first page, **On this day** (per day and content filter; never
  cache a result that lost years to failed requests: `ApiClient.onThisDayIncomplete`).
- Photos/Random are not cached (the server answers in ~50 ms; the wait is image loading, handled by
  Glide).
- **Server compatibility**: Immich 3.x answers 400 to datetimes without an offset; search dates are
  sent as UTC with `Z` (`ApiClient.dateTimeFormatter`). `/timeline/bucket` is columnar; its
  `fileCreatedAt` (UTC) feeds the date pill of month views.
- Number formatting always groups thousands (`ui/UiFormat`).
- Some videos show a black tile: the server has no thumbnail for them (404 on `/assets/{id}/thumbnail`).
  That is an Immich-side problem (regenerate the missing thumbnails there), not an app bug.
- Hidden assets: `POST /search/metadata` with `visibility: "hidden"` lists them. On the test server
  they were all motion-photo videos, last changed on the same day, i.e. an Immich-side process.

## Languages
Follows the Android TV language; English (default) and Spanish. UI text is written in English in
the code and looked up with `Tr.t("…")` (`shared/util/Tr.kt` → string `t_<normalised text>`);
counts with `Tr.photos(n)` / `Tr.people(n)` (`%d` patterns). Resources: `res/values*/strings_tr.xml`
(generated), `res/values*/arrays.xml` (option lists), `mediaslider/…/strings_viewer.xml`. The
generator and the ES dictionary are in `docs/redesign/i18n-gen.py` / `i18n-es.py`
(see `docs/redesign/I18N.md`): add the Spanish text for every new `Tr.t` string, then run it.
Dates and month names come from the locale (`DateFormat.getBestDateTimePattern`).

## Other behaviour worth knowing
- **Delete photo**: the remote's red button (`KEYCODE_PROG_RED`, 183) → `MainActivity` →
  `KeyEventsViewModel.postDeleteEvent` (`SharedFlow`, no replay) → moves the focused asset in any
  photo grid/row (`GenericAssetFragment`, `PhotoRowsFragment`) or the current asset in the viewer
  (`ImmichMediaSlider`) to the Immich trash, and tracks deleted IDs in `FavoriteCache.deletedIds`.
  The button is mapped with Key Mapper, whose constraint "App in foreground" must point to the
  installed id (`javipas.android.tv.immich[.debug]`). Turn off "Repeat until released" there.
  **If the button stops deleting** (seen on two onn. 4K Plus boxes, Google TV 14, Key Mapper 4.0.0-beta.04):
  1. Check the app first: `adb shell input keyevent 183` with a photo on screen must move it to the trash.
     If it does, the app is fine and the problem is the mapping.
  2. Check the remote: `adb shell getevent -lt` while pressing. The onn remote's star button arrives as
     `KEY_SPREADSHEET` (Linux 423), Android `KEYCODE_MACRO_1` (313), "Macro 1" in Key Mapper.
  3. In Key Mapper, the key map must read: Trigger "Macro 1 (Any device)", Action "Input KEYCODE_PROG_RED"
     (no repeat), Constraint "Immich TV is in foreground". Three causes found so far:
     - Trigger bound to one specific "Onn-Remote Keyboard": with two HID remotes bonded, presses are
       ignored. Gear on the trigger key > Device > "Any device".
     - Constraint pointing at the wrong package: it was built by hand-editing an export, or from the
       "Recently used constraints" chip, which keeps upstream's `nl.giejay.android.tv.immich`. It never
       matches, silently. Delete it and add it again from Add constraint > App in foreground > Immich TV.
     - Key Mapper's keyboard not selected (needed for "Input key"): `adb shell ime set
       io.github.sds100.keymapper/.system.inputmethod.KeyMapperImeService`. A force-stop of Key Mapper
       switches the keyboard back to Gboard.
  `MAIN: PROG_RED button pressed` is logged only with Settings > "Modo depuración" on.
- **Jump to date matrix from Random viewer**: when the viewer (`ImmichMediaSlider`) is opened from
  `RandomAssetsFragment`, pressing `↑` (`KEYCODE_DPAD_UP`) while the info panel/video controls are
  closed navigates to `TimelineFragment` (`R.id.photoGridFragment`) for that photo's `timeBucket`
  with `focusAssetId` set so initial focus lands on the exact photo in its chronological month grid.
  **Motion/live photos:** Immich hides the video part of a Pixel motion photo (`*.MP.mp4`,
  `visibility: hidden`) so the still photo shows once. A hidden video is not in the timeline, so a
  video from Random jumps to its still instead: `ApiClient.stillOfLiveVideo` finds the image whose
  `livePhotoVideoId` is the video, taken within a minute of it (`Asset.livePhotoVideoId`).
- **Send to WhatsApp (GOWA)**: optional feature configured via git-ignored `local.properties`
  (`gowa.url`, `gowa.phone`, and optional `gowa.user`, `gowa.password`, `gowa.deviceId` →
  `BuildConfig.GOWA_*`). When unset, `WhatsAppSender.isConfigured()` is `false` and the button is
  hidden. When configured, the viewer info panel (`↓`) enables **"Enviar a WhatsApp"** (`MediaSliderView`
  `onSendWhatsAppRequested`), which opens a TV recipient picker (`ImmichMediaSlider` + `WhatsAppSender`)
  showing `"Yo mismo"`, SharedPreferences-pinned recipients (`whatsapp_pinned_recipients`, long-press OK
  to pin/unpin), recent chats (`/chats?limit=50`), and on-demand full lists of groups
  (`/user/my/groups`) and contacts (`/user/my/contacts`). Selecting a recipient sends the preview JPEG
  or playback MP4 to `/send/image` or `/send/video` with date/location/people caption.
- Leanback gotchas met: `scale_frame` content is replaced on every page change (do not add views
  to it); `BrowseSupportFragment` shows its own title (kept empty); programmatic grids need explicit
  focus handling at their edges; a `HorizontalGridView` inside a vertical list needs a fixed height
  and `setNumRows(1)`.

## Face recognition and smart search (machine learning)
- The server runs the ML jobs (faces, CLIP smart search, OCR) through a separate service on port 3003.
  Its `machineLearning.urls` setting accepts a list: the first reachable one is used and the next
  one is the fallback, so a GPU machine can be listed first and the NAS CPU second.
- Optional GPU set-up: run the `immich-machine-learning:<server version>-cuda` image on a PC with an
  NVIDIA card (Docker with the NVIDIA container toolkit, or Docker Desktop + WSL2 on Windows), open
  port 3003 on the LAN only. Check the container logs for the CUDA execution provider, otherwise it
  silently runs on CPU; very new GPUs (Blackwell) may need a newer CUDA build.
- The PC must be on to be used; when it is off the server falls back without failing jobs.
- Worth it mainly to reprocess a large library (e.g. changing the face model); for new photos the
  CPU fallback is enough. Addresses of the server and the PC belong in `DEVICES.local.md`.

## Repository hygiene
Version: `app/build.gradle` (`versionName`, currently 4.0.1). Release APK name comes from
`ImmichTV-<version>.apk`; publish it as a GitHub Release (v4.0 published with the APK).
Compiled APKs are not committed (`*.apk` ignored; publish as GitHub Releases). On GitHub both
repos (app and viewer) were forks of giejay's. The app's Android identity is already independent:
release `applicationId` is `javipas.android.tv.immich` (debug adds `.debug`), while the Kotlin
namespace remains `nl.giejay.android.tv.immich`. This package ID change does not require GitHub to
approve or detach the repository.

The GitHub repository `picajoso/Immich-Android-TV` is still marked as a fork of
`giejay/Immich-Android-TV`. Making it independent on GitHub is a separate operation called
detaching it from the fork network. There are child forks, so the self-service “Leave fork network”
option is unavailable; GitHub documents support-assisted detachment or extraction for forks with
children. Extraction would make this repository the root of a new network and move its child forks
with it. Detachment leaves those child forks in the original network. Preservation of releases,
stars, and other metadata should be confirmed with GitHub before requesting a change.

A support request about extraction was submitted, but GitHub's virtual assistant closed it because
the account only has self-service support resources (Community Discussions, Docs, Skills). No
repository changes were made. If revisiting this, ask in GitHub Community about eligibility and
data preservation first. Avoid deleting/recreating the repository unless willing to lose associated
metadata and configurations.
