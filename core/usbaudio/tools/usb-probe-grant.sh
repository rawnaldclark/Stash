#!/system/bin/sh
# Runs ON THE PHONE, as the adb shell user. It grants Stash's debug app the USB permission for a DAC with no dialog,
# for a phone nobody can tap. See core/usbaudio/README.md ("The USB permission without a tap").
#
#   adb push core/usbaudio/tools/usb-probe-grant.sh /data/local/tmp/
#   adb shell sh /data/local/tmp/usb-probe-grant.sh check        try it now, 3 seconds, in the foreground
#   adb shell sh /data/local/tmp/usb-probe-grant.sh 900          in the background for 900 s: unplug, plug the DAC in
#   adb shell sh /data/local/tmp/usb-probe-grant.sh 900 --always also makes the app the DAC's default handler
#   adb shell cat /data/local/tmp/usb-probe-grant.log            what it did
#
# The program is UsbProbeShellGrant in the debug APK (app/src/debug), run with app_process. It has not been run on
# a phone yet: whether it works, and whether it outlives the cable being pulled, is what the log file tells.

# Another package (a side-by-side copy of the debug app): PKG=com.stash.app.usbprobe sh usb-probe-grant.sh check
PKG=${PKG:-com.stash.app.debug}
MAIN=com.stash.app.debug.usbprobe.UsbProbeShellGrant
LOG=/data/local/tmp/usb-probe-grant.log

APK=$(pm path "$PKG" | head -n 1 | cut -d: -f2)
if [ -z "$APK" ]; then
    echo "$PKG is not installed"
    exit 1
fi

if [ "$1" = "check" ]; then
    CLASSPATH="$APK" app_process / "$MAIN" "$PKG" --wait 3
    exit $?
fi

SECONDS_TO_WAIT=${1:-900}
ALWAYS=$2
# nohup and no terminal: adbd sends the shell a hang-up when the cable is pulled, and this must go on without it.
CLASSPATH="$APK" nohup app_process / "$MAIN" "$PKG" --wait "$SECONDS_TO_WAIT" $ALWAYS >"$LOG" 2>&1 </dev/null &
echo "started in the background (pid $!) for $SECONDS_TO_WAIT s; log: $LOG"
