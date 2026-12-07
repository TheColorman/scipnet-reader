if [[ $# -ne 0 ]]; then
    fail "Usage: nix run .#emulator"
fi

start_or_reuse_avd
wait_on_owned_avd
