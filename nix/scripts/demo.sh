if [[ $# -ne 0 ]]; then
    fail "Usage: nix run .#emulator (or .#demo)"
fi

start_or_reuse_avd

# Check the AVD and run the operation on the same connection. ADB can
# recycle transport IDs if its server restarts after device discovery.
avd_shell() {
    adb -t "$transport" shell -T "
        if [ \"\$(getprop ro.boot.qemu.avd_name)\" != '$SCIPNET_AVD_NAME' ]; then
            echo 'Refusing to use a device other than $SCIPNET_AVD_NAME.' >&2
            exit 1
        fi
        exec $1
    "
}

apk=$SCIPNET_APK

# Preserve data from older development installs signed with the local Android
# debug key. Only try a key after matching its certificate to the installed APK.
install_apk() {
    local file=$1 size
    size=$(stat -c %s "$file")
    avd_shell "pm install -r -S $size" < "$file"
}

install_with_existing_key() (
    local temporary installed_path installed_digest certificates candidate candidate_digest matched=
    temporary=$(mktemp -d) || return 1
    trap 'rm -f -- "$temporary/installed.apk" "$temporary/update.apk" "$temporary/update.apk.idsig"; rmdir -- "$temporary" || true' EXIT

    installed_path=$(avd_shell 'pm path org.scipnet.reader' | sed -n 's/^package://p' | head -n 1)
    [[ $installed_path =~ ^/data/app/[a-zA-Z0-9._~=/+-]+/base\.apk$ ]] || return 1
    avd_shell "cat '$installed_path'" > "$temporary/installed.apk" || return 1
    certificates=$("$SCIPNET_APKSIGNER" verify --print-certs "$temporary/installed.apk") || return 1
    [[ $(grep -c '^Signer #[0-9]* certificate SHA-256 digest:' <<< "$certificates") == 1 ]] || return 1
    installed_digest=$(sed -n 's/^Signer #1 certificate SHA-256 digest: //p' <<< "$certificates")
    [[ $installed_digest =~ ^[[:xdigit:]]{64}$ ]] || return 1

    for candidate in \
        "${ANDROID_EMULATOR_HOME:-/nonexistent}/debug.keystore" \
        "${ANDROID_USER_HOME:-/nonexistent}/debug.keystore" \
        "${XDG_CONFIG_HOME:-$HOME/.config}/.android/debug.keystore" \
        "$HOME/.android/debug.keystore"; do
        [[ -f $candidate ]] || continue
        candidate_digest=$(keytool -exportcert -keystore "$candidate" -storepass android \
            -alias androiddebugkey 2>/dev/null | sha256sum | cut -d ' ' -f 1)
        if [[ $candidate_digest == "$installed_digest" ]]; then
            matched=$candidate
            break
        fi
    done
    [[ -n $matched ]] || return 1
    printf 'Using the existing Android debug key to preserve the emulator app data.\n'
    "$SCIPNET_APKSIGNER" sign --ks "$matched" --ks-key-alias androiddebugkey \
        --ks-pass pass:android --key-pass pass:android --out "$temporary/update.apk" "$apk" || return 1
    install_apk "$temporary/update.apk"
)

if ! install_output=$(install_apk "$apk" 2>&1); then
    printf '%s\n' "$install_output" >&2
    if [[ $install_output != *INSTALL_FAILED_UPDATE_INCOMPATIBLE* ]] || ! install_with_existing_key; then
        fail "Could not install the app. Existing app data was not removed. If signatures differ, use the matching Android debug key or a separate emulator."
    fi
else
    printf '%s\n' "$install_output"
fi

launch_status=0
launch=$(avd_shell "am start -W -n org.scipnet.reader/.MainActivity" </dev/null) || launch_status=$?
printf '%s\n' "$launch"
if (( launch_status != 0 )) || ! grep -Fxq 'Status: ok' <<< "$launch"; then
    fail "Android did not report a successful app launch."
fi

if [[ -n $emulator_pid ]]; then
    printf 'SCiPNET Reader is running. Close the emulator window or press Ctrl+C to stop.\n'
fi
wait_on_owned_avd
