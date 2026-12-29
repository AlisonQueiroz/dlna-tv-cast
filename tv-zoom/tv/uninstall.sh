#!/bin/sh
D=/var/lib/webosbrew/foto-zoom; L=/var/luna-service2-dev; N=org.casa.fotozoom
rm -f /var/lib/webosbrew/init.d/S97foto-zoom $L/roles.d/$N.json $L/client-permissions.d/$N.json $L/manifests.d/$N.json
[ -f /tmp/foto-zoom.pid ] && kill $(cat /tmp/foto-zoom.pid) 2>/dev/null
P=$(pidof tv-zoom) && kill $P
rm -rf /tmp/tv-zoom /tmp/foto-zoom.d /tmp/foto-zoom.log /tmp/foto-zoom.pid $D; ls-control scan-volatile-dirs >/dev/null 2>&1; sync; echo removed
