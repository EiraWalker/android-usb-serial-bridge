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
result=$(sh "$root/integrations/zephyr/zephyr-shell" usb --device '/dev/example port' --port 2)
expected=$(printf '<%s>\n' open --wake --escape --device '/dev/example port' --port 2)
[ "$result" = "$expected" ]
if sh "$root/integrations/zephyr/zephyr-shell" unused >"$fixture/rejected" 2>&1; then
    printf '%s\n' 'Unknown operation incorrectly accepted' >&2
    exit 1
fi
printf '%s\n' 'PASS: Zephyr wrapper selects wake and escape and preserves explicit port arguments.'
