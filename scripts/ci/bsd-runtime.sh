#!/bin/sh
# Builds the release archive with a bundled Java runtime on this BSD, then installs it with the system Java removed.
set -eu
fail() { echo "FAIL: $*" >&2; sudo tail -40 /var/log/jtak.log 2>/dev/null || true; exit 1; }
PATH="$PATH:/usr/pkg/bin:/usr/pkg/sbin"

portable="$(ls rel/jtak-*-portable.tar.gz)"
version="$(basename "$portable" | sed 's/^jtak-//; s/-portable.tar.gz$//')"
modules="$(cat rel/modules.txt)"

case "$(uname -s)" in
	FreeBSD) os=freebsd ;;
	OpenBSD) os=openbsd ;;
	NetBSD) os=netbsd ;;
	DragonFly) os=dragonfly ;;
	*) fail "not a BSD: $(uname -s)" ;;
esac
case "$(uname -p 2>/dev/null || uname -m)" in
	amd64 | x86_64) arch=x64 ;;
	aarch64 | arm64) arch=aarch64 ;;
	*) fail "unsupported CPU $(uname -p)" ;;
esac

# Installs the newest packaged JDK, which carries the jmods jlink needs, and prints its home.
jdk_home() {
	case "$os" in
		freebsd | dragonfly)
			for v in 25 21; do
				sudo env ASSUME_ALWAYS_YES=yes pkg install -y "openjdk$v" >&2 && { echo "/usr/local/openjdk$v"; return 0; }
			done ;;
		openbsd)
			for v in 25 21; do
				sudo pkg_add -I "jdk%$v" >&2 && { ls -d /usr/local/jdk-"$v"* | head -n 1; return 0; }
			done ;;
		netbsd)
			PATH="$PATH:/usr/pkg/bin:/usr/pkg/sbin"
			command -v pkgin >/dev/null || sudo env PKG_PATH="https://cdn.NetBSD.org/pub/pkgsrc/packages/NetBSD/$(uname -p)/$(uname -r | cut -d_ -f1)/All" pkg_add pkgin >&2
			sudo "$(command -v pkgin)" -y update >&2
			for v in 25 21; do
				sudo "$(command -v pkgin)" -y install "openjdk$v" >&2 && { echo "/usr/pkg/java/openjdk$v"; return 0; }
			done ;;
	esac
	return 1
}

remove_jdk() {
	v="$(basename "$home" | tr -dc 0-9 | cut -c1-2)"
	case "$os" in
		freebsd | dragonfly) sudo env ASSUME_ALWAYS_YES=yes pkg delete -y "openjdk$v" && sudo env ASSUME_ALWAYS_YES=yes pkg autoremove -y ;;
		openbsd) sudo pkg_delete "jdk%$v" && sudo pkg_delete -a ;;
		netbsd) sudo "$(command -v pkgin)" -y remove "openjdk$v" && sudo "$(command -v pkgin)" -y autoremove ;;
	esac
}

home="$(jdk_home)" || fail "no JDK package with jmods for $os-$arch"
[ -f "$home/jmods/java.base.jmod" ] || fail "the $os JDK at $home has no jmods"
"$home/bin/java" -version

# Java 21 keeps elliptic curves and signatures in a module of their own, which the list made with a newer Java does not name.
[ ! -f "$home/jmods/jdk.crypto.ec.jmod" ] || modules="$modules,jdk.crypto.ec"

name="jtak-$version-$os-$arch"
rm -rf "$name" out
mkdir out
tar xzf "$portable"
mv "jtak-$version-portable" "$name"
"$home/bin/jlink" --module-path "$home/jmods" --add-modules "$modules" --strip-debug --no-header-files \
	--no-man-pages --compress=zip-6 --output "$name/runtime"
if [ "$os" = netbsd ]; then
	# NetBSD's JDK finds its own libraries through an absolute run path, so the copy points them at its own folders.
	sudo "$(command -v pkgin)" -y install patchelf >&2
	chmod -R u+w "$name/runtime"
	for f in "$name"/runtime/bin/*; do
		patchelf --set-rpath '$ORIGIN/../lib:$ORIGIN/../lib/server' "$f"
	done
	for f in "$name"/runtime/lib/*.so; do
		patchelf --set-rpath '$ORIGIN:$ORIGIN/server' "$f"
	done
	patchelf --set-rpath '$ORIGIN:$ORIGIN/..' "$name/runtime/lib/server/libjvm.so"
	sudo "$(command -v pkgin)" -y remove patchelf >&2
fi
tar czf "out/$name.tar.gz" "$name"
ls -l "out/$name.tar.gz"

remove_jdk
! ls "$home/bin/java" >/dev/null 2>&1 || fail "the system JDK is still installed"
"$name/runtime/bin/java" -version || fail "the bundled runtime does not start without the system JDK"

{ sudo env JTAK_ARCHIVE="$PWD/out/$name.tar.gz" sh scripts/install.sh </dev/null 2>&1 || echo "INSTALL-FAILED"; } | tee /tmp/install.log
! grep -q INSTALL-FAILED /tmp/install.log || fail install
i=0
until curl -fs http://127.0.0.1:8080/Marti/api/version >/dev/null 2>&1 || ftp -o - http://127.0.0.1:8080/Marti/api/version >/dev/null 2>&1; do
	i=$((i + 1)); [ $i -lt 180 ] || fail "the server did not answer"; sleep 1
done
ps -axwwo user,command | grep '[j]tak-server.jar run' | grep -q '^jtak ' || fail "the server does not run as jtak"
sudo jtak uninstall
rm -rf "$name"
echo "PASS: $name on $(uname -sr)"
