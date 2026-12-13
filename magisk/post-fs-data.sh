#!/system/bin/sh
# Remove skip_mount if it exists — this script runs even when skip_mount
# is present, so it guarantees the module's filesystem overlay is active
# on the next boot.
MODDIR="${0%/*}"
rm -f "$MODDIR/skip_mount"

# Fallback for sepolicy.rule.  Magisk applies that file from its preinit
# partition; on a phone with none (/debug_ramdisk/.magisk/preinit is just a
# tmpfs) the rule is silently skipped, and the app's su calls then fail with
# "Cannot connect to daemon: Permission denied" - no root, no call audio.
# Applying the same rule live is harmless when the file already took effect.
if command -v magiskpolicy >/dev/null 2>&1; then
    magiskpolicy --live "allow priv_app_36 magisk unix_stream_socket { getopt connectto }" 2>/dev/null
fi
