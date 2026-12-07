# SCiPNET Reader

An Android reader for the SCP Wiki, starting with an offline demo. The demo
includes two original sample entries; it does not fetch SCP Wiki articles yet.

## Run the demo on Linux

The demo targets `x86_64-linux` and requires Nix with `nix-command` and
`flakes` enabled. For the graphical emulator, use a desktop session with access
to `/dev/kvm`. The flake builds the SDK with Google's
[Android SDK license](https://developer.android.com/studio/terms) accepted. The
first build downloads the SDK, emulator image, and Gradle dependencies.

From the root of your checkout:

```sh
nix run
```

This is also available as `nix run .#demo`. It builds the debug APK from your
current checkout, creates or reuses the `scipnet-api35` virtual device, and
installs and opens the app there. It does not install to a connected phone.
Close the emulator window or press Ctrl+C to stop an emulator started by the
demo. An already-running emulator stays open.

Tap either sample entry to open it. Use Android Back or the toolbar arrow to
return to the archive.

### Emulator and build commands

To start just the emulator (without building the app):

```sh
nix run .#emulator
```

Run `nix run .#demo` from a second terminal to install on that emulator.
Both commands honor `ANDROID_AVD_HOME` if you keep virtual devices in a custom
directory.

To build the APK without starting an emulator:

```sh
nix develop --command gradle :app:assembleDebug
```

The output is `app/build/outputs/apk/debug/app-debug.apk`.
