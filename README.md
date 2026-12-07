# SCiPNET Reader

An Android reader for the SCP Wiki, starting with an offline demo. The demo
includes two original sample entries; it does not fetch SCP Wiki articles yet.

## Run the demo on Linux

The dev shell targets `x86_64-linux` and requires Nix with `nix-command` and
`flakes` enabled. For the graphical emulator, use a desktop session with access
to `/dev/kvm`. The flake builds the SDK with Google's
[Android SDK license](https://developer.android.com/studio/terms) accepted. The
first build downloads the SDK, emulator image, and Gradle dependencies.

From the project directory, build the debug APK:

```sh
nix develop
gradle :app:assembleDebug
```

In another terminal, enter the dev shell, create the virtual device (first run
only), and start it:

```sh
nix develop
avdmanager create avd --name scipnet-api35 --package 'system-images;android-35;default;x86_64'
emulator -avd scipnet-api35 -gpu software
```

Accept the default hardware profile when prompted. Once the emulator has booted
to the Android home screen, run these commands from the first terminal:

```sh
adb -e install -r app/build/outputs/apk/debug/app-debug.apk
adb -e shell am start -n org.scipnet.reader/.MainActivity
```

Tap either sample entry to open it. Use Android Back or the toolbar arrow to
return to the archive.
