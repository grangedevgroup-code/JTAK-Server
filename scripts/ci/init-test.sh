#!/bin/sh
# Boots a container with a real init system as PID 1, installs JTAK under it, and checks start, crash recovery, firewall rules and uninstall.
set -eu
kind="$1"
root="$(cd "$(dirname "$0")/../.." && pwd)"
work="$(mktemp -d)"
trap 'podman rm -f "jtak-$kind" >/dev/null 2>&1 || true; rm -rf "$work"' EXIT
caps="--cap-add NET_ADMIN --cap-add NET_RAW"
case "$kind" in
	openrc)
		cat >"$work/Containerfile" <<'C'
FROM docker.io/library/alpine:latest
RUN apk add --no-cache openrc curl nftables && sed -i 's/^tty/#tty/' /etc/inittab && \
    printf 'rc_sys="docker"\nrc_provide="net"\n' >> /etc/rc.conf && mkdir -p /run/openrc && touch /run/openrc/softlevel
CMD ["/sbin/init"]
C
		;;
	sysvinit)
		cat >"$work/Containerfile" <<'C'
FROM docker.io/devuan/devuan:daedalus
RUN apt-get update -qq && DEBIAN_FRONTEND=noninteractive apt-get install -y -qq sysvinit-core iptables curl >/dev/null && \
    update-alternatives --set iptables /usr/sbin/iptables-legacy && update-alternatives --set ip6tables /usr/sbin/ip6tables-legacy && \
    sed -i '/getty/d' /etc/inittab
CMD ["/sbin/init"]
C
		;;
	runit)
		cat >"$work/Containerfile" <<'C'
FROM ghcr.io/void-linux/void-glibc:latest
RUN xbps-install -Syu xbps && xbps-install -Sy runit-void curl
CMD ["sh", "-c", "mkdir -p /run/runit/runsvdir && ln -sfn /etc/runit/runsvdir/default /run/runit/runsvdir/current && exec runsvdir -P /var/service"]
C
		;;
	*) echo "unknown init system $kind" >&2; exit 2 ;;
esac
podman build -q -t "jtak-$kind" "$work" >/dev/null
# shellcheck disable=SC2086
podman run -d --name "jtak-$kind" $caps -v "$root:/t:ro" "jtak-$kind" >/dev/null
sleep 5
podman exec -e REQUIRE_FIREWALL="${REQUIRE_FIREWALL:-0}" "jtak-$kind" sh /t/scripts/ci/init-check.sh "$kind"
