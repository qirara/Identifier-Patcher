# Runs at install time under Magisk, KernelSU, or APatch.

# The interceptor is a 64-bit library injected into the keystore daemon, which is 64-bit on every
# supported device; refuse 32-bit-only devices rather than fail silently.
if [ "$ARCH" != "arm64" ] && [ "$ARCH" != "x64" ]; then
  abort "! TEESimulator requires a 64-bit device"
fi

# TrickyStore intercepts the same keystore path; running both would double-hook it. Disable it via
# its manager's marker (kept, not deleted, so removing us lets the user re-enable it).
for ts in /data/adb/modules/tricky_store /data/adb/modules_update/tricky_store; do
  if [ -d "$ts" ] && [ ! -f "$ts/disable" ]; then
    ui_print "- Disabling TrickyStore (it hooks the same keystore path)"
    touch "$ts/disable"
  fi
done

# The earlier Java build of Identifier-Patcher (module id identifier_patcher) injects its own
# interceptor into the same keystore2 process; two of them in one keystore would both rewrite every
# key request. Disable it the same way (kept, not deleted, so removing us lets the user go back).
for ip in /data/adb/modules/identifier_patcher /data/adb/modules_update/identifier_patcher; do
  if [ -d "$ip" ] && [ ! -f "$ip/disable" ]; then
    ui_print "- Disabling the older Identifier-Patcher build (it hooks the same keystore path)"
    touch "$ip/disable"
  fi
done

# Seed the configuration on first install without clobbering existing files.
mkdir -p /data/adb/teesim
# Adopt a keybox the user already set up for TrickyStore when we have none of our own.
if [ ! -f /data/adb/teesim/keybox.xml ] && [ -f /data/adb/tricky_store/keybox.xml ]; then
  ui_print "- Adopting the keybox from TrickyStore"
  cp /data/adb/tricky_store/keybox.xml /data/adb/teesim/keybox.xml
fi
if [ ! -f /data/adb/teesim/config.json ]; then
  cp "$MODPATH/config.default.json" /data/adb/teesim/config.json
  # Upgrading from the older Java build: carry its ATTESTATION_ID_* values into the seeded hardware
  # profile, so the device keeps attesting the right ids without retyping them. Blank stays blank
  # (= leave that id as the system sends it). Only a value made of characters an id can hold is
  # copied, so nothing in a hand-edited file can break the JSON or the sed below.
  OLD_IDS=/data/adb/identifier_patcher/attestation_ids.txt
  if [ -f "$OLD_IDS" ]; then
    for pair in BRAND:brand DEVICE:device PRODUCT:product MANUFACTURER:manufacturer \
        MODEL:model SERIAL:serial IMEI:imei MEID:meid SECOND_IMEI:imei2; do
      tag=${pair%%:*}
      key=${pair#*:}
      val=$(sed -n "s/^[[:space:]]*ATTESTATION_ID_${tag}[[:space:]]*=//p" "$OLD_IDS" | tail -n 1 \
        | tr -d '\r' | sed 's/^[[:space:]]*//;s/[[:space:]]*$//')
      [ -n "$val" ] || continue
      if printf '%s' "$val" | grep -qx '[A-Za-z0-9._+ -]\{1,64\}'; then
        sed -i "s|\"$key\": \"\"|\"$key\": \"$val\"|" /data/adb/teesim/config.json
        ui_print "- Carried $key over from the older Identifier-Patcher"
      else
        ui_print "- Not carrying $key over from the older Identifier-Patcher (unexpected characters)"
      fi
    done
  fi
fi

# Ship only the ABI this device runs; the other ABI's native libraries are dead weight here.
case "$ARCH" in
  arm64) rm -rf "$MODPATH/x86_64" ;;
  x64) rm -rf "$MODPATH/arm64-v8a" ;;
esac

set_perm_recursive "$MODPATH" 0 0 0755 0644
set_perm "$MODPATH/daemon" 0 0 0755
for abi in arm64-v8a x86_64; do
  [ -f "$MODPATH/$abi/inject" ] && set_perm "$MODPATH/$abi/inject" 0 0 0755
  [ -f "$MODPATH/$abi/teesim-uds" ] && set_perm "$MODPATH/$abi/teesim-uds" 0 0 0755
done
