#!/bin/sh
# Installs JTAK on a BSD virtual machine with Java from the system packages and checks the service end to end.
set -eu
fail() { echo "FAIL: $*" >&2; sudo tail -40 /var/log/jtak.log 2>/dev/null || true; exit 1; }
# The published release goes in first, so that its download and checksum run with this system's own tools and without GitHub's lookup.
sudo sh -c 'echo "127.0.0.1 api.github.com" >> /etc/hosts'
sudo sh scripts/install.sh </dev/null >/tmp/release.log 2>&1 || { tail -20 /tmp/release.log; fail "the published release does not install"; }
grep 'is installed' /tmp/release.log
{ sudo env JTAK_ARCHIVE="$PWD/dist/jtak-ci-portable.tar.gz" sh scripts/install.sh </dev/null 2>&1 || echo "INSTALL-FAILED"; } | tee /tmp/install.log
! grep -q INSTALL-FAILED /tmp/install.log || fail install
grep 'is installed' /tmp/install.log
i=0
until curl -fs http://127.0.0.1:8080/Marti/api/version >/dev/null 2>&1 || ftp -o - http://127.0.0.1:8080/Marti/api/version >/dev/null 2>&1; do
	i=$((i + 1)); [ $i -lt 180 ] || fail "the server did not answer"; sleep 1
done
echo "server answers"
ps -axwwo user,command | grep '[j]tak-server.jar run' | grep -q '^jtak ' || { ps -axwwo user,command | grep '[j]ava'; fail "the server does not run as jtak"; }
ps -axwwo user,command | grep -q '[j]tak-server.jar agent' || fail "the control agent is not running"
sudo jtak user add install-check --password "Install-check-2026"
sudo jtak user list | grep -q '^install-check in=' || fail "the new account is not in the list"
data=$(ps -axwwo command | sed -n 's/.*[j]tak-server.jar run --data \([^ ]*\).*/\1/p' | head -1)
others=$(sudo find "$data" ! -user jtak)
[ -n "$data" ] && [ -z "$others" ] || fail "commands left files of another account in $data: $others"
sudo jtak uninstall
sleep 8
! ps -axwwo command | grep -q '[j]tak-server.jar' || fail "JTAK still runs after uninstall"
echo "PASS: $(uname -sr)"
