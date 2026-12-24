#!/bin/sh
# Builds release archives with a trimmed Java runtime for each platform, given a version and optional targets.
set -eu

VERSION="${1:?version required}"
shift || true
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="$ROOT/dist"
CACHE="${JTAK_JDK_CACHE:-$ROOT/build/jdks}"
FEATURE=25
ALL_TARGETS="linux-x64 linux-aarch64 linux-ppc64le linux-s390x linux-riscv64 linux-musl-x64 linux-musl-aarch64 macos-x64 macos-aarch64 windows-x64 windows-aarch64"
TARGETS="${*:-$ALL_TARGETS}"
API="https://api.adoptium.net/v3/binary/latest/$FEATURE/ga"
RELEASES="https://github.com/adoptium/temurin$FEATURE-binaries/releases"

die() { printf 'package: %s\n' "$*" >&2; exit 1; }

# Compares a file with the checksum published at an address.
check_sha256() {
	want="$(curl -fsSL --retry 3 "$2" | awk '{print $1}')"
	got="$(sha256sum "$1" | awk '{print $1}')"
	[ -n "$want" ] && [ "$want" = "$got" ] || die "the download does not match $2"
}

host_target() {
	case "$(uname -m)" in
		x86_64 | amd64) echo x64 ;;
		aarch64 | arm64) echo aarch64 ;;
		*) die "unsupported build host $(uname -m)" ;;
	esac
}

adoptium() {
	case "$1" in
		linux-musl-*) echo "alpine-linux ${1#linux-musl-}" ;;
		linux-*) echo "linux ${1#linux-}" ;;
		macos-*) echo "mac ${1#macos-}" ;;
		windows-*) echo "windows ${1#windows-}" ;;
		*) die "unknown target $1" ;;
	esac
}

# Prints the address of a Temurin file, taken from Adoptium's newest GitHub release when its API does not answer.
temurin_url() {
	os="$1"; arch="$2"; kind="$3"
	url="$(curl -fsS --retry 3 -o /dev/null -w '%{redirect_url}' "$API/$os/$arch/$kind/hotspot/normal/eclipse" || true)"
	if [ -z "$url" ]; then
		tag="$(curl -fsS --retry 3 -o /dev/null -w '%{redirect_url}' "$RELEASES/latest")"
		tag="${tag##*/}"
		build="$(printf '%s' "${tag#jdk-}" | sed 's/%2B/_/; s/+/_/')"
		ext=tar.gz
		[ "$os" != windows ] || ext=zip
		url="$RELEASES/download/$tag/OpenJDK${FEATURE}U-${kind}_${arch}_${os}_hotspot_$build.$ext"
	fi
	printf '%s' "$url"
}

fetch() {
	os="$1"; arch="$2"; kind="$3"; dest="$4"
	if [ -d "$dest" ]; then
		return
	fi
	mkdir -p "$CACHE"
	tmp="$CACHE/download.$$"
	rm -rf "$tmp"
	mkdir -p "$tmp"
	url="$(temurin_url "$os" "$arch" "$kind")"
	curl -fsSL --retry 3 -o "$tmp/archive" "$url"
	check_sha256 "$tmp/archive" "$url.sha256.txt"
	if unzip -tq "$tmp/archive" >/dev/null 2>&1; then
		(cd "$tmp" && unzip -q archive)
	else
		(cd "$tmp" && tar xzf archive)
	fi
	rm -f "$tmp/archive"
	inner="$(find "$tmp" -mindepth 1 -maxdepth 1 -type d | head -n 1)"
	mv "$inner" "$dest"
	rm -rf "$tmp"
}

# Eclipse Temurin has no Windows on Arm build, so that runtime comes from the Microsoft Build of OpenJDK.
fetch_microsoft() {
	dest="$1"
	if [ -d "$dest" ]; then
		return
	fi
	mkdir -p "$CACHE"
	tmp="$CACHE/download.$$"
	rm -rf "$tmp"
	mkdir -p "$tmp"
	url="https://aka.ms/download-jdk/microsoft-jdk-$FEATURE-windows-aarch64.zip"
	curl -fsSL --retry 3 -o "$tmp/archive.zip" "$url"
	check_sha256 "$tmp/archive.zip" "$url.sha256sum.txt"
	(cd "$tmp" && unzip -q archive.zip)
	jmods="$(find "$tmp" -mindepth 2 -maxdepth 2 -type d -name jmods | head -n 1)"
	[ -n "$jmods" ] || die "the Microsoft JDK has no jmods"
	mv "$jmods" "$dest"
	rm -rf "$tmp"
}

cd "$ROOT"
./gradlew --console=plain -q -PjtakVersion="$VERSION" jar
JAR="$ROOT/build/libs/jtak-server.jar"
HOST_JAR="$ROOT/plugin-host/build/libs/jtak-plugin-host.jar"
[ -f "$JAR" ] || die "jar not built"
[ -f "$HOST_JAR" ] || die "plugin host jar not built"

fetch linux "$(host_target)" jdk "$CACHE/host-jdk"
JLINK="$CACHE/host-jdk/bin/jlink"
# Asks jdeps which Java modules the server and the plugin host use so the trimmed runtime runs both.
MODULES="$("$CACHE/host-jdk/bin/jdeps" --multi-release 25 --print-module-deps --ignore-missing-deps "$JAR" "$HOST_JAR")"
[ -n "$MODULES" ] || { echo "jdeps found no modules" >&2; exit 1; }
printf 'Using %s\n' "$("$CACHE/host-jdk/bin/java" -version 2>&1 | head -n 1)"

rm -rf "$OUT"
mkdir -p "$OUT"

stage() {
	dir="$1"
	mkdir -p "$dir/bin" "$dir/lib"
	cp "$JAR" "$dir/lib/jtak-server.jar"
	cp "$ROOT/src/dist/bin/jtak" "$ROOT/src/dist/bin/jtak.cmd" "$dir/bin/"
	chmod 755 "$dir/bin/jtak"
	cp "$ROOT/LICENSE" "$dir/"
	[ -f "$ROOT/README.md" ] && cp "$ROOT/README.md" "$dir/"
	printf '%s\n' "$VERSION" > "$dir/VERSION"
}

for t in $TARGETS; do
	set -- $(adoptium "$t")
	jm="$CACHE/jmods-$t"
	if [ "$t" = windows-aarch64 ]; then
		fetch_microsoft "$jm"
	else
		fetch "$1" "$2" jmods "$jm"
	fi
	name="jtak-$VERSION-$t"
	dir="$OUT/$name"
	stage "$dir"
	"$JLINK" --module-path "$jm" --add-modules "$MODULES" --strip-debug --no-header-files --no-man-pages \
		--compress=zip-6 --output "$dir/runtime"
	if [ "${t#windows}" != "$t" ]; then
		rm -f "$dir/bin/jtak"
		(cd "$OUT" && "$CACHE/host-jdk/bin/jar" -cfM "$name.zip" "$name")
	else
		rm -f "$dir/bin/jtak.cmd"
		(cd "$OUT" && tar czf "$name.tar.gz" "$name")
	fi
	rm -rf "$dir"
	printf 'built %s\n' "$name"
done

portable="jtak-$VERSION-portable"
stage "$OUT/$portable"
(cd "$OUT" && "$CACHE/host-jdk/bin/jar" -cfM "$portable.zip" "$portable" && tar czf "$portable.tar.gz" "$portable" && rm -rf "$portable")
cp "$JAR" "$OUT/jtak-server-$VERSION.jar"

hostname="jtak-plugin-host-$VERSION"
hostdir="$OUT/$hostname/tak-plugins"
rm -rf "$OUT/$hostname"
mkdir -p "$hostdir/lib" "$hostdir/conf/plugins"
cp "$HOST_JAR" "$hostdir/jtak-plugin-host.jar"
printf '{"version": "%s", "description": "Runs official TAK Server plugins", "http": true, "takPluginHost": true}\n' "$VERSION" > "$hostdir/plugin.json"
printf 'Put TAK Server plugin jars here.\n' > "$hostdir/lib/README.txt"
printf 'Put plugin settings here as CLASSNAME.yaml.\n' > "$hostdir/conf/plugins/README.txt"
(cd "$OUT/$hostname" && "$CACHE/host-jdk/bin/jar" -cfM "../$hostname.zip" tak-plugins)
rm -rf "$OUT/$hostname"

(cd "$OUT" && sha256sum ./*.tar.gz ./*.zip ./*.jar | sed 's| \./| |' > SHA256SUMS)
cat "$OUT/SHA256SUMS"
