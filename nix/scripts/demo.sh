if [[ $# -ne 0 ]]; then
    fail "Usage: nix run .#demo"
fi

if [[ ! -f settings.gradle || ! -f app/build.gradle ]]; then
    fail "Run this command from the root of your SCiPNET Reader checkout."
fi

gradle :app:assembleDebug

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

apk=app/build/outputs/apk/debug/app-debug.apk
apk_size=$(stat -c %s "$apk")
avd_shell "pm install -r -S $apk_size" < "$apk"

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
