# SCiPNET Reader

SCiPNET Reader is a vibe-coded Android app that allows you to read SCP-wiki
articles on your phone, download them offline, and track your progress.

Run `nix build` to build a signed debug APK at `result/scipnet-reader.apk`,
or `nix run .#emulator` to build and launch it in an Android emulator.
The emulator launcher preserves data from an older installation when its
signing certificate matches a local Android debug key. If the matching key is
unavailable, it stops without uninstalling the app.

## Releases

`nix build .#scipnet-reader-unsigned-release` builds an unsigned, non-debuggable
release APK at `result/scipnet-reader.apk`. Pushing any Git tag runs the release
workflow: it builds that APK, signs and verifies it outside Nix, then creates a
GitHub Release with the signed APK. A tag must point to a revision containing
the workflow. No tag or release is created by the build itself.
The offline release build skips AGP's `lintVitalRelease` task because its
release-only lint dependencies are not in the pinned dependency cache.

Before the first release, generate one persistent private key (for example,
outside the repository; choose strong passwords when prompted):

```sh
keytool -genkeypair -v -keystore ~/scipnet-release.jks -alias scipnet \
  -keyalg RSA -keysize 4096 -validity 10000
base64 -w 0 ~/scipnet-release.jks | gh secret set ANDROID_KEYSTORE_BASE64
```

The second command uses the GitHub CLI to save the key as an Actions secret
without printing it. In the repository's GitHub Actions secrets, also set
`ANDROID_KEYSTORE_PASSWORD` to the keystore password, `ANDROID_KEY_ALIAS` to
`scipnet` (or your chosen alias), and
`ANDROID_KEY_PASSWORD` to the key password. Treat the base64 output as private;
don't put it in shell history, logs, or files in the repository. **Never commit
the keystore or put it in the Nix store.** Back it up securely and reuse the
same key for all releases: losing it prevents updates signed with that key.

The release certificate differs from the debug certificate, so an existing
debug installation cannot be upgraded in place; uninstalling it removes its
app data. Increase `versionCode` in `app/build.gradle` for every subsequent
release to allow Android upgrades, and update `versionName` as appropriate.
If publication fails after a GitHub Release is created, complete or delete
that release before rerunning the workflow for the same tag.

This project falls under the AI:X classification of [0rwx](https://0rwx.com/) model.

[!AI:X logo](https://raw.githubusercontent.com/NamtaoProductions/0rwx.com/108078203f642cdfc03fdfdc98a0cdc1561e8fa3/static/AI-X-dark.svg)
