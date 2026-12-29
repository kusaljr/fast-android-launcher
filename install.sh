#!/usr/bin/env bash
# Installs ios-shell.apk and gives it everything it needs, over ADB. Safe to re-run.
# The grants survive updates (adb install -r) but not an uninstall.
#
# If the install fails with INSTALL_FAILED_VERIFICATION_FAILURE, Play Protect is refusing it:
# switch off Settings > Developer options > "Verify apps over USB" for the install
# (adb shell settings put global verifier_verify_adb_installs 0; delete the setting afterwards).
set -euo pipefail
cd "$(dirname "$0")"
P=com.f22.iosshell
adb install -r ios-shell.apk
adb shell "
cmd package compile -m speed -f $P
pm grant $P android.permission.READ_EXTERNAL_STORAGE
pm grant $P android.permission.READ_MEDIA_IMAGES
appops set $P WRITE_SETTINGS allow
appops set $P SYSTEM_ALERT_WINDOW allow
appops set $P RUN_ANY_IN_BACKGROUND allow
dumpsys deviceidle whitelist +$P
appwidget grantbind --package $P --user 0
cmd notification allow_dnd $P
cmd notification allow_listener $P/$P.ShellNotifications
settings put secure enabled_accessibility_services $P/$P.ShellService
settings put secure accessibility_enabled 1
cmd role add-role-holder android.app.role.HOME $P
# Phone, Notes, Clock, Calculator (bundled): contacts and the call log, placing and answering
# calls, exact alarms, and the default dialer role so calls arrive at the iOS call screen and
# the Dynamic Island. Samsung's Phone stays installed; ./restore.sh hands the role back.
# Camera (bundled) needs the camera, and the microphone for video.
for perm in READ_CONTACTS WRITE_CONTACTS READ_CALL_LOG WRITE_CALL_LOG CALL_PHONE READ_PHONE_STATE ANSWER_PHONE_CALLS POST_NOTIFICATIONS CAMERA RECORD_AUDIO; do
  pm grant $P android.permission.\$perm
done
appops set $P SCHEDULE_EXACT_ALARM allow
appops set $P USE_FULL_SCREEN_INTENT allow 2>/dev/null
cmd role add-role-holder android.app.role.DIALER $P
# Hide the stock clock/icons/shade so the iOS status bar replaces them (resets on reboot;
# never include 'home' or 'recents' here), then tell the app so it draws its own bar.
cmd statusbar send-disable-flag statusbar-expansion clock system-icons notification-icons
am start -n $P/.SettingsActivity --ez blocked true >/dev/null
sleep 2
input keyevent HOME
"
echo "Installed. Restore the stock phone with ./restore.sh"
