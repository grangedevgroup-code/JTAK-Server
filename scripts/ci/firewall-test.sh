#!/bin/sh
# Installs JTAK under systemd with firewalld or ufw active and checks that its ports open on install and close on uninstall.
set -eu
kind="$1"
root="$(cd "$(dirname "$0")/../.." && pwd)"
work="$(mktemp -d)"
trap 'podman rm -f "jtak-$kind" >/dev/null 2>&1 || true; rm -rf "$work"' EXIT
case "$kind" in
	firewalld)
		printf 'FROM registry.fedoraproject.org/fedora:latest\nRUN dnf -y -q install systemd firewalld procps-ng curl && systemctl enable firewalld\nCMD ["/sbin/init"]\n' >"$work/Containerfile"
		count='firewall-cmd --list-ports | wc -w'
		;;
	ufw)
		printf 'FROM docker.io/library/ubuntu:latest\nRUN apt-get update -qq && DEBIAN_FRONTEND=noninteractive apt-get install -y -qq systemd systemd-sysv ufw curl procps >/dev/null && systemctl enable ufw\nCMD ["/sbin/init"]\n' >"$work/Containerfile"
		count='ufw status | grep -c jtak || true'
		;;
	*) echo "unknown firewall $kind" >&2; exit 2 ;;
esac
podman build -q -t "jtak-$kind" "$work" >/dev/null
podman run -d --name "jtak-$kind" --systemd=always --cap-add NET_ADMIN --cap-add NET_RAW -v "$root:/t:ro" "jtak-$kind" >/dev/null
sleep 8
[ "$kind" = ufw ] && podman exec "jtak-$kind" ufw --force enable >/dev/null
podman exec "jtak-$kind" sh -c 'JTAK_ARCHIVE=/t/dist/jtak-ci-linux-x64.tar.gz sh /t/scripts/install.sh' >/dev/null
podman exec "jtak-$kind" sh -c 'for i in $(seq 60); do curl -fs http://127.0.0.1:8080/Marti/api/version && exit 0; sleep 1; done; exit 1'
opened="$(podman exec "jtak-$kind" sh -c "$count")"
[ "$opened" -ge 6 ] || { echo "FAIL: $kind opened $opened ports" >&2; exit 1; }
podman exec "jtak-$kind" jtak uninstall >/dev/null
left="$(podman exec "jtak-$kind" sh -c "$count")"
[ "$left" -eq 0 ] || { echo "FAIL: $kind kept $left rules after uninstall" >&2; exit 1; }
echo "PASS: $kind opened $opened and removed them"
