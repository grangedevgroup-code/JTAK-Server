#!/bin/sh
# Runs inside an init-system container: sets up a default-deny firewall, installs, then checks the service end to end.
set -eu
kind="$1"
fail() { echo "FAIL: $*" >&2; tail -30 /var/log/jtak.log 2>/dev/null || true; exit 1; }
pids() {
	for p in /proc/[0-9]*; do
		c=$(tr '\0' ' ' 2>/dev/null <"$p/cmdline" || true)
		case "$c" in *"jtak-server.jar $1 "*) echo "${p#/proc/}" ;; esac
	done
}
owner() { stat -c %U "/proc/$1"; }
as_jtak() {
	if command -v su >/dev/null 2>&1; then su -s /bin/sh jtak -c "$1"; else chpst -u jtak sh -c "$1"; fi
}
# Runs commands as root and checks that the server's account can still open everything in its folder.
check_commands() {
	jtak user add "$1" --password "Install-check-2026" >/tmp/commands.log 2>&1 && jtak user list >>/tmp/commands.log 2>&1 || { cat /tmp/commands.log; fail "commands with a $1 server"; }
	grep -q "^$1 in=" /tmp/commands.log || { cat /tmp/commands.log; fail "the new account is not in the list"; }
	others=$(ls -lAR "$data" | grep '^[-dl]' | grep -v ' jtak  *jtak ' || true)
	[ -z "$others" ] || fail "commands with a $1 server left files of another account: $others"
}
fw=none
case "$kind" in
	openrc)
		nft add table inet filter
		nft add chain inet filter input '{ type filter hook input priority 0; policy drop; }'
		nft add rule inet filter input iif lo accept
		fw=nft
		;;
	sysvinit)
		if iptables -S INPUT >/dev/null 2>&1; then
			iptables -A INPUT -i lo -j ACCEPT
			iptables -P INPUT DROP
			fw=iptables
		elif [ "${REQUIRE_FIREWALL:-0}" = 1 ]; then
			fail "legacy iptables is not available on this kernel"
		fi
		;;
esac
archive=/t/dist/jtak-ci-linux-x64.tar.gz
if ls /lib/ld-musl-* >/dev/null 2>&1; then archive=/t/dist/jtak-ci-linux-musl-x64.tar.gz; fi
JTAK_ARCHIVE=$archive sh /t/scripts/install.sh >/tmp/install.log 2>&1 || { cat /tmp/install.log; fail "install"; }
grep -q "is installed ($kind)" /tmp/install.log || { cat /tmp/install.log; fail "the installer did not use $kind"; }
i=0
until [ -n "$(pids run)" ] && curl -fs http://127.0.0.1:8080/Marti/api/version >/dev/null; do
	i=$((i + 1)); [ $i -lt 90 ] || fail "the server did not answer"; sleep 1
done
[ "$(owner "$(pids run)")" = jtak ] || fail "the server does not run as jtak"
[ -n "$(pids agent)" ] || fail "the control agent is not running"
[ "$(owner "$(pids agent)")" = root ] || fail "the control agent does not run as root"
case "$fw" in
	nft) [ "$(nft list chain inet filter input | grep -c '"jtak"')" = 2 ] || fail "nftables rules missing" ;;
	iptables) [ "$(iptables -S INPUT | grep -c 'comment jtak')" = 2 ] || fail "iptables rules missing" ;;
esac
old="$(pids run)"
kill -9 "$old"
i=0
until [ -n "$(pids run)" ] && [ "$(pids run)" != "$old" ]; do
	i=$((i + 1)); [ $i -lt 60 ] || fail "the server did not come back after a crash"; sleep 1
done
case "$fw" in
	nft) [ "$(nft list chain inet filter input | grep -c '"jtak"')" = 2 ] || fail "nftables rules duplicated after restart" ;;
	iptables) [ "$(iptables -S INPUT | grep -c 'comment jtak')" = 2 ] || fail "iptables rules duplicated after restart" ;;
esac
program=$(tr '\0' '\n' <"/proc/$(pids agent)/cmdline" | grep 'jtak-server.jar$')
sum=$(sha256sum "$program" | cut -d' ' -f1)
data=$(tr '\0' '\n' <"/proc/$(pids run)/cmdline" | sed -n '/^--data$/{n;p;}')
control="$data-agent"
[ -d "$control/staged" ] || fail "the agent has no folder for staged programs at $control"
request=11111111-2222-3333-4444-555555555555
cp "$program" /tmp/unsigned.jar
chmod 644 /tmp/unsigned.jar
printf '{"id":"%s","action":"update","args":{"file":"%s.jar","sha256":"%s"},"by":"ci"}' "$request" "$sum" "$sum" >/tmp/request.json
chmod 644 /tmp/request.json
as_jtak "cp /tmp/unsigned.jar $control/staged/$sum.jar && cp /tmp/request.json $control/requests/$request.json"
i=0
until grep -q '"finished"' "$control/results/$request.json" 2>/dev/null; do
	i=$((i + 1)); [ $i -lt 30 ] || fail "the agent did not answer an update request"; sleep 1
done
grep -q 'not signed' "$control/results/$request.json" || { cat "$control/results/$request.json"; fail "an unsigned update was not refused"; }

old_agent="$(pids agent)"
old="$(pids run)"
jtak update /tmp/unsigned.jar >/tmp/update.log 2>&1 || { cat /tmp/update.log; fail "an administrator could not install a program file"; }
i=0
until [ -n "$(pids run)" ] && [ "$(pids run)" != "$old" ] && [ -n "$(pids agent)" ] && [ "$(pids agent)" != "$old_agent" ]; do
	i=$((i + 1)); [ $i -lt 60 ] || fail "the server and agent did not both restart after an update"; sleep 1
done
i=0
until curl -fs http://127.0.0.1:8080/Marti/api/version >/dev/null; do
	i=$((i + 1)); [ $i -lt 60 ] || fail "the server did not answer after an update"; sleep 1
done
check_commands running
case "$kind" in
	openrc) rc-service jtak stop ;;
	sysvinit) service jtak stop ;;
	runit) sv stop jtak ;;
esac >/dev/null 2>&1
i=0
while [ -n "$(pids run)" ]; do
	i=$((i + 1)); [ $i -lt 30 ] || fail "the server did not stop"; sleep 1
done
check_commands stopped
jtak uninstall >/tmp/uninstall.log 2>&1 || { cat /tmp/uninstall.log; fail "uninstall"; }
sleep 8
[ -z "$(pids run)" ] || fail "the server still runs after uninstall"
[ -z "$(pids agent)" ] || fail "the agent still runs after uninstall"
case "$fw" in
	nft) ! nft list chain inet filter input | grep -q '"jtak"' || fail "nftables rules left after uninstall" ;;
	iptables) ! iptables -S INPUT | grep -q 'comment jtak' || fail "iptables rules left after uninstall" ;;
esac
echo "PASS: $kind with firewall $fw"
