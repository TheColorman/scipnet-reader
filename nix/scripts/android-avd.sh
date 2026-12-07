# Use the local ADB server, even if a remote server is set in the caller's shell.
unset ADB_SERVER_SOCKET ANDROID_ADB_SERVER_ADDRESS

emulator_pid=

fail() {
    printf '%s: %s\n' "${0##*/}" "$*" >&2
    exit 1
}

find_avd() {
    local devices candidate state details id name
    devices=$(timeout 5s adb devices -l) || return 1
    while read -r candidate state details; do
        [[ $candidate =~ ^emulator-[0-9]+$ && $state == device ]] || continue
        [[ $details =~ (^|[[:space:]])transport_id:([0-9]+)($|[[:space:]]) ]] || continue
        id=${BASH_REMATCH[2]}
        name=$(timeout 3s adb -t "$id" shell -n -T getprop ro.boot.qemu.avd_name 2>/dev/null) || continue
        if [[ $name == "$SCIPNET_AVD_NAME" ]]; then
            printf '%s %s\n' "$candidate" "$id"
            return 0
        fi
    done <<< "$devices"
    return 1
}

ensure_avd() {
    local avds
    avds=$(emulator -list-avds) || fail "Could not list Android virtual devices."
    if ! grep -Fxq "$SCIPNET_AVD_NAME" <<< "$avds"; then
        printf 'Creating Android virtual device %s…\n' "$SCIPNET_AVD_NAME"
        avdmanager create avd --name "$SCIPNET_AVD_NAME" --package "$SCIPNET_AVD_IMAGE" <<< no
        printf '\n'
    fi
}

stop_owned_avd() {
    kill "$emulator_pid" 2>/dev/null || true
    wait "$emulator_pid" 2>/dev/null || true
}

wait_for_avd() {
    local deadline=$((SECONDS + 180)) device boot_completed
    printf 'Waiting for %s to boot…\n' "$SCIPNET_AVD_NAME"
    while (( SECONDS < deadline )); do
        if device=$(find_avd); then
            read -r serial transport <<< "$device"
            if boot_completed=$(timeout 5s adb -t "$transport" shell -n -T getprop sys.boot_completed 2>/dev/null) &&
                [[ $boot_completed == 1 ]]; then
                return 0
            fi
        fi
        if [[ -n $emulator_pid ]] && ! kill -0 "$emulator_pid" 2>/dev/null; then
            fail "The emulator exited before booting. See the emulator output above."
        fi
        sleep 1
    done
    fail "Timed out waiting for $SCIPNET_AVD_NAME to boot."
}

start_or_reuse_avd() {
    local android_home lock_fd device
    # avdmanager honors XDG_CONFIG_HOME, but the emulator falls back to $HOME.
    # Give both tools the same explicit directory and reuse existing AVDs there.
    android_home=${ANDROID_EMULATOR_HOME:-${ANDROID_USER_HOME:-${XDG_CONFIG_HOME:-$HOME}/.android}}
    export ANDROID_AVD_HOME="${ANDROID_AVD_HOME:-$android_home/avd}"
    mkdir -p "$ANDROID_AVD_HOME"
    timeout 10s adb start-server || fail "Could not start the local ADB server."

    # Prevent another invocation from launching the same AVD before ADB sees it.
    exec {lock_fd}>"$ANDROID_AVD_HOME/$SCIPNET_AVD_NAME.start.lock"
    flock -w 180 "$lock_fd" || fail "Could not acquire the startup lock for $SCIPNET_AVD_NAME."

    if device=$(find_avd); then
        read -r serial transport <<< "$device"
        printf 'Using running %s (%s).\n' "$SCIPNET_AVD_NAME" "$serial"
    else
        ensure_avd
        emulator -avd "$SCIPNET_AVD_NAME" -gpu software {lock_fd}>&- &
        emulator_pid=$!
        trap stop_owned_avd EXIT
        trap 'exit 130' INT
        trap 'exit 143' TERM
    fi

    wait_for_avd
    exec {lock_fd}>&-
}

wait_on_owned_avd() {
    if [[ -n $emulator_pid ]]; then
        local status=0
        wait "$emulator_pid" || status=$?
        trap - EXIT
        return "$status"
    fi
}
