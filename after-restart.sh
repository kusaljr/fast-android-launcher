#!/usr/bin/env bash
# What a restart of the phone undoes, over ADB: hides the stock status bar and shade again, and starts
# the helper (rust_helper) that lets Control Center switch mobile data. Unlock the phone first.
# Safe to re-run.
set -euo pipefail
cd "$(dirname "$0")"
P=com.f22.iosshell
H=/data/local/tmp/iosshell_helper
adb wait-for-device
adb shell "old=\$(pidof iosshell_helper) && kill \$old; true"
adb push iosshell_helper $H >/dev/null
adb shell "
cmd statusbar send-disable-flag statusbar-expansion clock system-icons notification-icons
am start -n $P/.SettingsActivity --ez blocked true >/dev/null
uid=\$(cmd package list packages -U $P | head -n 1 | sed 's/.*uid://')
chmod 700 $H
setsid $H \$uid </dev/null >/dev/null 2>&1 &
sleep 3
input keyevent HOME
pidof iosshell_helper >/dev/null && echo 'Status bar and mobile data switch are ready.' || echo 'The mobile data helper did not start.'
"
