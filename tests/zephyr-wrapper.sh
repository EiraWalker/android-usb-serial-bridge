#!/bin/sh
# Test only the wrapper contract, not Android or physical USB.
set -eu
root=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
mkdir -p "$root/build"
fixture=$(mktemp -d "$root/build/zephyr-wrapper-test.XXXXXXXX")
trap 'rm -rf -- "$fixture"' EXIT
cat > "$fixture/usb-serial" <<'MOCK'
#!/bin/sh
printf '<%s>\n' "$@"
MOCK
chmod +x "$fixture/usb-serial"
export PATH="$fixture:$PATH"
result=$(sh "$root/integrations/zephyr/zephyr-shell" usb --device '/dev/example port' --port 2 --baud 9600 --wake)
expected=$(printf '<%s>\n' open --miniterm --escape --device '/dev/example port' --port 2 --baud 9600 --wake)
[ "$result" = "$expected" ]
wrapper="$root/integrations/zephyr/zephyr-shell"
shell=$(command -v sh)
if [ "$(sh "$wrapper")" != "$(printf '<%s>\n' open --miniterm --escape)" ]; then
    printf '%s\n' 'No-argument launch must select interactive USB without wake bytes' >&2
    exit 1
fi
[ "$(sh "$wrapper" list)" = '<list>' ]
[ "$(sh "$wrapper" doctor)" = '<doctor>' ]
result=$(sh "$wrapper" ble --device '02:A1:B2:C3:D4:E5')
[ "$result" = "$(printf '<%s>\n' ble --miniterm --escape --device '02:A1:B2:C3:D4:E5')" ]
sh "$wrapper" --help >"$fixture/help"
grep -F 'zephyr-shell ble --device' "$fixture/help" >/dev/null
grep -F 'zephyr-shell doctor' "$fixture/help" >/dev/null
grep -F 'zephyr-shell wifi' "$fixture/help" >/dev/null
if PATH="$fixture" "$shell" "$wrapper" wifi >"$fixture/missing" 2>&1; then
    printf '%s\n' 'An unconfigured Wi-Fi client must not fall back to USB' >&2
    exit 1
fi
grep -F 'zephyr-lan' "$fixture/missing" >/dev/null
cat > "$fixture/zephyr-lan" <<'MOCK'
#!/bin/sh
printf '<LAN:%s>\n' "$@"
MOCK
chmod +x "$fixture/zephyr-lan"
result=$(sh "$wrapper" wifi --command 'board ping smoke test')
[ "$result" = "$(printf '<LAN:%s>\n' --command 'board ping smoke test')" ]
if sh "$root/integrations/zephyr/zephyr-shell" unused >"$fixture/rejected" 2>&1; then
    printf '%s\n' 'Unknown operation incorrectly accepted' >&2
    exit 1
fi
printf '%s\n' 'PASS: Zephyr USB, BLE, Wi-Fi, help, list, doctor, and exact argument forwarding.'
