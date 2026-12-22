#!/bin/sh
# The launcher's health check (LAUNCHER_HEALTH_CHECK, Dockerfile): healthy once this connector answers on its own port
# with the code of the version the launcher runs, so another program on the port (the image shares Couchdog's network)
# never proves a version that didn't start.
host=${HOST:-127.0.0.1}
case $host in
    0.0.0.0 | :: | "") host=127.0.0.1 ;;
    *:*) host="[$host]" ;;
esac
curl -fsS --max-time 5 "http://$host:${PORT:-8810}/health" | grep -Eq "\"versionCode\": *${LAUNCHER_APP_CODE:?}[,}]"
