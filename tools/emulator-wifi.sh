#!/bin/sh
# The emulator sometimes boots with a Wi-Fi that carries nothing; switching it off and on repairs it.
for try in 1 2 3 4 5; do
  for s in 1 2 3 4 5 6 7 8 9 10; do
    adb shell dumpsys connectivity | grep 'NetworkAgentInfo.*WIFI' | grep -q 'VALIDATED' && { echo "Wi-Fi works"; exit 0; }
    sleep 2
  done
  echo "Wi-Fi without connection, restarting it ($try)"
  adb shell svc wifi disable; sleep 2; adb shell svc wifi enable
done
echo "The emulator has no working Wi-Fi"; adb shell dumpsys connectivity | grep NetworkAgentInfo; exit 1
