#!/bin/sh
# Runs the installer from mounted release archives inside a container and checks that the server answers.
set -eu
case "$(uname -m)" in
	x86_64) arch=x64 ;;
	aarch64) arch=aarch64 ;;
	*) arch="$(uname -m)" ;;
esac
libc=""
if ls /lib/ld-musl-* >/dev/null 2>&1; then libc="musl-"; fi
a="/t/dist/jtak-ci-linux-$libc$arch.tar.gz"
[ -f "$a" ] || a=/t/dist/jtak-ci-portable.tar.gz
echo "installing $a"
JTAK_ARCHIVE=$a sh /t/scripts/install.sh
i=0
while [ $i -lt "${JTAK_WAIT:-60}" ]; do
	if grep -q 'started:' /var/log/jtak.log 2>/dev/null; then
		echo "server started"
		exit 0
	fi
	sleep 1
	i=$((i + 1))
done
cat /var/log/jtak.log 2>/dev/null || true
exit 1
