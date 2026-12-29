#!/bin/sh
# Run on the TV, next to tv-zoom, S97foto-zoom and uninstall.sh.
set -e
D=/var/lib/webosbrew/foto-zoom; L=/var/luna-service2-dev; N=org.casa.fotozoom; H=$(cd "$(dirname "$0")" && pwd)
mkdir -p $D
[ "$H" = "$D" ] || { cp "$H/tv-zoom" $D/tv-zoom.new; mv $D/tv-zoom.new $D/tv-zoom; cp "$H/uninstall.sh" $D/; }
chmod 755 $D/tv-zoom
echo '{"exeName":"'$D'/tv-zoom","type":"regular","allowedNames":["'$N'"],"permissions":[{"service":"'$N'","outbound":["com.webos.media","com.webos.service.photorenderer","com.webos.service.tv.display","com.webos.service.tv.sound","com.webos.service.tv.avblock","com.webos.service.videosinkmanager","com.webos.applicationManager"]}]}' > $L/roles.d/$N.json
echo '{"'$N'":["all"]}' > $L/client-permissions.d/$N.json
echo '{"id":"'$N'","version":"0.1.0","roleFiles":["'$L'/roles.d/'$N'.json"],"clientPermissionFiles":["'$L'/client-permissions.d/'$N'.json"]}' > $L/manifests.d/$N.json
# scan-volatile-dirs only adds new names; a changed permission needs the full reload.
ls-control scan-services >/dev/null 2>&1 || true
cp "$H/S97foto-zoom" /var/lib/webosbrew/init.d/S97foto-zoom; chmod 755 /var/lib/webosbrew/init.d/S97foto-zoom
[ -f /tmp/foto-zoom.pid ] && kill $(cat /tmp/foto-zoom.pid) 2>/dev/null || true
P=$(pidof tv-zoom) && kill $P || true; sleep 1
sh /var/lib/webosbrew/init.d/S97foto-zoom; sync; sleep 2
pidof tv-zoom >/dev/null && echo installed || { echo "not running:"; cat /tmp/foto-zoom.log; exit 1; }
