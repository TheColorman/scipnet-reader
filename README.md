# SCiPNET Reader

An offline-capable Android reader for the SCP Wiki, using the
[SCP Data API](https://scp-data.tedivm.com/).

## Build and run on Linux

The APK build and emulator launcher target `x86_64-linux` and require Nix with `nix-command` and
`flakes` enabled. For the graphical emulator, use a desktop session with access
to `/dev/kvm`. The flake builds the SDK with Google's
[Android SDK license](https://developer.android.com/studio/terms) accepted. The
first build downloads the SDK and pinned Gradle dependencies. The emulator image
is downloaded only when running the emulator.

From the root of your checkout:

```sh
nix build
adb install -r result/scipnet-reader.apk
```

`nix build` produces `result/scipnet-reader.apk`, a signed debug APK for Android
11 or newer. It builds in the Nix sandbox without a local Gradle cache or network
access; dependencies are fetched separately using the hashes in
`nix/pkgs/scipnet-reader/deps.json`. Builds use a fixed **public, development-only**
debug signing key, never a production signing identity. An installation signed
with a different debug key must be uninstalled before installing this APK.

To build, install, and launch the app on its emulator:

```sh
nix run .#emulator
```

This is also available as `nix run .#demo`. It builds the same APK from your
current checkout, creates or reuses the `scipnet-api35` virtual device, and
installs and opens the app there. It does not install to a connected phone.
Close the emulator window or press Ctrl+C to stop an emulator started by the
launcher. An already-running emulator stays open.

### Emulator and build commands

To start just the emulator (without building the app):

```sh
nix run .#emulator-only
```

Run `nix run .#demo` from a second terminal to install on that emulator.
Both commands honor `ANDROID_AVD_HOME` if you keep virtual devices in a custom
directory.

For an iterative, non-sandboxed development build:

```sh
nix develop --command gradle :app:assembleDebug
```

The output is `app/build/outputs/apk/debug/app-debug.apk`.

### Updating pinned Gradle dependencies

After changing Gradle dependencies, regenerate the Nix dependency lock from the
checkout root (this step requires network access):

```sh
nix build .#scipnet-reader.mitmCache.updateScript -o update-gradle-deps
./update-gradle-deps
nix build
nix flake check
```

The updater uses Bubblewrap for isolation; on systems without user namespaces,
run it with `USE_BWRAP=0 ./update-gradle-deps`. Commit the updated `deps.json`.

## Browse and read

- Home shows the saved catalog and refreshes it when connected.
  The numbered series, Lost SCP Series, Top Rated, Tales, and other hubs come
  from the API's daily snapshots. All-time rankings use the canonical Wiki
  ranking, fetched live and cached for offline use.
- Search matches article numbers, titles, and authors, including series aliases.
  The initial metadata index requires a connection and is saved for offline search.
- Opening an uncached article may take a moment: the API publishes article
  bodies in batches, not as individual requests. When the API has no entry,
  the reader tries the original Wiki page. Previously opened pages and their
  downloaded assets are available offline.
- **Profile → History** shows articles opened on this device. Articles are marked
  **Reading** when opened and **Read** when you reach the end. You can also use
  **Mark as read** from the reader menu.
- Choose **Download** from the reader menu. Depth `0` saves the current page;
  each additional level follows links to other supported SCP Wiki pages.
  Nested downloads exclude artist/author credit links, license links, and
  footer navigation rather than treating them as related articles.
  **Downloads** shows progress and saved pages, and **Profile** shows storage
  used and recent activity.
  On Android 13 or newer, the first download asks for notification permission.
  Progress and completion notifications open **Downloads** when tapped.
  **Profile → Settings** lets you change the default depth, the number of
  simultaneous page downloads, and the pause between pages per download slot.
  New installs use one slot and a one-second pause.
- The reader's **Text size** controls use **−**, **+**, and **Reset**. Tap a
  supported image to open it full-screen with pinch or double-tap zoom and
  drag to pan.
- The reader preserves the page's styles and fonts where available. Use
  **Open on SCP Wiki** for pages or interactions the snapshot cannot reproduce,
  and **Source and credits** for the author, original link, and license. Use
  **Copy URL** there to copy the source link.

Article text is attributed to the SCP Wiki and its authors under
[CC BY-SA 3.0](https://creativecommons.org/licenses/by-sa/3.0/) unless otherwise
stated. Individual assets may have separate terms on the source page.
The app interface uses Inter, bundled under the
[SIL Open Font License](app/src/main/assets/licenses/inter-ofl.txt).
