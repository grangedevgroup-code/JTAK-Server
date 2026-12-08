#!/bin/sh
# Runs the installer from mounted release archives inside a container and checks that the server answers.
set -eu
a=/t/dist/jtak-ci-linux-x64.tar.gz
if ls /lib/ld-musl-* >/dev/null 2>&1; then a=/t/dist/jtak-ci-linux-musl-x64.tar.gz; fi
JTAK_ARCHIVE=$a sh /t/scripts/install.sh
i=0
while [ $i -lt 60 ]; do
	if grep -q 'started:' /var/log/jtak.log 2>/dev/null; then
		echo "server started"
		exit 0
	fi
	sleep 1
	i=$((i + 1))
done
cat /var/log/jtak.log 2>/dev/null || true
exit 1
