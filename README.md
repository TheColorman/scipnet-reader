# SCiPNET Reader

SCiPNET Reader is a vibe-coded Android app that allows you to read SCP-wiki
articles on your phone, download them offline, and track your progress.

Run `nix build` to build a signed debug APK at `result/scipnet-reader.apk`,
or `nix run .#emulator` to build and launch it in an Android emulator.
The emulator launcher preserves data from an older installation when its
signing certificate matches a local Android debug key. If the matching key is
unavailable, it stops without uninstalling the app.

This project falls under the AI:X classification of [0rwx](https://0rwx.com/) model.

[!AI:X logo](https://raw.githubusercontent.com/NamtaoProductions/0rwx.com/108078203f642cdfc03fdfdc98a0cdc1561e8fa3/static/AI-X-dark.svg)
