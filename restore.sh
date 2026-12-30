#!/usr/bin/env bash
# Puts the stock One UI home, status bar, lock screen and Phone (default dialer) back. Add --uninstall to remove the app.
set -euo pipefail
P=com.f22.iosshell
adb shell "
cmd statusbar send-disable-flag none
helper=\$(pidof iosshell_helper) && kill \$helper
cmd role add-role-holder android.app.role.HOME com.sec.android.app.launcher
# Re-enable stock Samsung apps in case they were disabled after bundling into ios-shell.
for pkg in com.samsung.android.dialer com.samsung.android.incallui com.samsung.android.app.contacts \
           com.sec.android.app.clockpackage com.samsung.android.app.notes com.sec.android.app.popupcalculator; do
  pm enable "\$pkg" >/dev/null 2>&1 || true
done
# Calls go back to Samsung's Phone and its call screen.
cmd role add-role-holder android.app.role.DIALER com.samsung.android.dialer
settings delete secure enabled_accessibility_services
cmd notification disallow_listener $P/$P.ShellNotifications
am force-stop $P
input keyevent HOME
"
[ "${1:-}" = "--uninstall" ] && adb uninstall $P
echo "Stock phone restored."
