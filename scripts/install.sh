#!/bin/sh
# Installs or upgrades JTAK Server and starts it as a service.
set -eu

REPO="${JTAK_REPO:-grangedevgroup-code/JTAK-Server}"
TAG_PREFIX="v"
PREFIX="${JTAK_PREFIX:-/opt/jtak}"

say() { printf '%s\n' "$*"; }
die() { printf 'jtak installer: %s\n' "$*" >&2; exit 1; }
have() { command -v "$1" >/dev/null 2>&1; }

as_root() {
	if [ "$(id -u)" -eq 0 ]; then
		"$@" </dev/null
	elif have sudo; then
		sudo "$@" </dev/null
	elif have doas; then
		doas "$@" </dev/null
	else
		die "run this installer as root"
	fi
}

detect_os() {
	case "$(uname -s)" in
		Linux) echo linux ;;
		Darwin) echo macos ;;
		FreeBSD) echo freebsd ;;
		OpenBSD) echo openbsd ;;
		NetBSD) echo netbsd ;;
		DragonFly) echo dragonfly ;;
		*) die "unsupported operating system: $(uname -s)" ;;
	esac
}

detect_arch() {
	m="$(uname -m)"
	# NetBSD names the family of boards there and the processor only with -p.
	if [ "$m" = evbarm ]; then m="$(uname -p)"; fi
	case "$m" in
		x86_64 | amd64) echo x64 ;;
		aarch64 | arm64 | armv8*) echo aarch64 ;;
		ppc64le) echo ppc64le ;;
		s390x) echo s390x ;;
		riscv64) echo riscv64 ;;
		mips64 | mips64el) echo mips64 ;;
		loongarch64) echo loongarch64 ;;
		*) echo "$m" ;;
	esac
}

is_musl() {
	if ls /lib/ld-musl-* >/dev/null 2>&1; then
		return 0
	fi
	if have ldd && ldd --version 2>&1 | grep -qi musl; then
		return 0
	fi
	return 1
}

download() {
	if have curl; then
		curl -fsSL --retry 3 --connect-timeout 20 -o "$2" "$1"
	elif have wget; then
		wget -q -T 30 -t 3 -O "$2" "$1"
	elif have fetch; then
		command fetch -q -o "$2" "$1"
	elif [ "$(uname -s)" = OpenBSD ] || [ "$(uname -s)" = NetBSD ]; then
		ftp -V -o "$2" "$1"
	else
		die "curl or wget is required"
	fi
}

checksum_of() {
	if have sha256sum; then
		sha256sum "$1" | awk '{print $1}'
	elif have shasum; then
		shasum -a 256 "$1" | awk '{print $1}'
	elif have sha256; then
		sha256 -q "$1"
	elif have openssl; then
		openssl dgst -sha256 "$1" | awk '{print $NF}'
	fi
}

latest_tag() {
	if download "https://api.github.com/repos/$REPO/releases/latest" "$WORK/latest.json" 2>/dev/null; then
		tag="$(grep -o '"tag_name": *"[^"]*"' "$WORK/latest.json" | head -n 1 | sed 's/.*"\([^"]*\)"$/\1/')"
		if [ -n "$tag" ]; then
			echo "$tag"
			return
		fi
	fi
	# GitHub answers only 60 lookups an hour from one address, but always serves the files of the latest release.
	if download "https://github.com/$REPO/releases/latest/download/SHA256SUMS" "$WORK/latest.sums" 2>/dev/null; then
		version="$(sed -n 's/.*jtak-server-\([0-9][0-9.]*\)\.jar$/\1/p' "$WORK/latest.sums" | head -n 1)"
		[ -z "$version" ] || echo "$TAG_PREFIX$version"
	fi
}

java_major() {
	j="$1"
	"$j" -version 2>&1 | head -n 1 | sed -n 's/.*version "\([0-9]*\).*/\1/p'
}

MIN_JAVA=21

# Prints the newest Java runtime on this system that is version 21 or later.
system_java() {
	best=""
	bestv=0
	for j in "${JAVA_HOME:-}/bin/java" java /usr/lib/jvm/*/bin/java /usr/lib64/jvm/*/bin/java /usr/local/openjdk*/bin/java \
		/usr/local/jdk-*/bin/java /usr/pkg/java/openjdk*/bin/java /opt/java/*/bin/java; do
		case "$j" in
			/*) ;;
			*) j="$(command -v "$j" 2>/dev/null || true)" ;;
		esac
		if [ -n "$j" ] && [ -x "$j" ]; then
			v="$(java_major "$j" 2>/dev/null || true)"
			if [ -n "$v" ] && [ "$v" -ge "$MIN_JAVA" ] && [ "$v" -gt "$bestv" ]; then
				best="$j"
				bestv="$v"
			fi
		fi
	done
	[ -n "$best" ] && echo "$best"
}

# Installs pkgin from the NetBSD binary package site when the system does not have it yet.
ensure_pkgin() {
	PATH="$PATH:/usr/pkg/bin:/usr/pkg/sbin"
	have pkgin && return 0
	say "Installing pkgin"
	as_root env PKG_PATH="https://cdn.NetBSD.org/pub/pkgsrc/packages/NetBSD/$(uname -p)/$(uname -r | cut -d_ -f1)/All" pkg_add pkgin
}

# Installs Java 25 from the system packages, or Java 21 where 25 is not packaged.
install_java() {
	say "Installing a Java runtime from the system packages"
	if have apt-get; then
		as_root apt-get update -qq
		for v in 25 21; do
			as_root env DEBIAN_FRONTEND=noninteractive apt-get install -y -qq "openjdk-$v-jre-headless" && return 0
		done
	elif have dnf; then
		for p in java-25-openjdk-headless java-latest-openjdk-headless java-21-openjdk-headless; do
			as_root dnf install -y -q "$p" && return 0
		done
	elif have yum; then
		as_root yum install -y -q java-21-openjdk-headless && return 0
	elif have zypper; then
		for v in 25 21; do
			as_root zypper --non-interactive install "java-$v-openjdk-headless" && return 0
		done
	elif have pacman; then
		as_root pacman -S --noconfirm --needed jre-openjdk-headless && return 0
	elif have apk; then
		for v in 25 21; do
			as_root apk add --no-cache "openjdk$v-jre-headless" && return 0
		done
	elif have xbps-install; then
		for p in openjdk25-jre openjdk21-jre openjdk-jre; do
			as_root xbps-install -Sy "$p" && return 0
		done
	elif have emerge; then
		for p in dev-java/openjdk-bin:25 dev-java/openjdk-jre-bin:21 dev-java/openjdk-bin:21; do
			as_root emerge --quiet --noreplace "$p" && return 0
		done
	elif [ "$(uname -s)" = OpenBSD ]; then
		for v in 25 21; do
			as_root pkg_add -I "jdk%$v" && return 0
		done
	elif [ "$(uname -s)" = NetBSD ]; then
		ensure_pkgin || return 1
		as_root "$(command -v pkgin)" -y update
		for v in 25 21; do
			as_root "$(command -v pkgin)" -y install "openjdk$v" && return 0
		done
	elif have pkg; then
		for v in 25 21; do
			as_root env ASSUME_ALWAYS_YES=yes pkg install -y "openjdk$v" && return 0
		done
	fi
	return 1
}

# Labels the program for SELinux when it lives outside /opt, as on atomic distributions, so services may run it.
label_selinux() {
	have selinuxenabled && selinuxenabled || return 0
	case "$PREFIX" in
		/opt/*) return 0 ;;
	esac
	if have semanage; then
		as_root semanage fcontext -a -t usr_t "$PREFIX(/.*)?" 2>/dev/null || as_root semanage fcontext -m -t usr_t "$PREFIX(/.*)?" 2>/dev/null || true
		as_root semanage fcontext -a -t bin_t "$PREFIX/(bin|runtime/bin)(/.*)?" 2>/dev/null || as_root semanage fcontext -m -t bin_t "$PREFIX/(bin|runtime/bin)(/.*)?" 2>/dev/null || true
		as_root restorecon -R "$PREFIX" 2>/dev/null && return 0
	fi
	as_root chcon -R -t usr_t "$PREFIX" 2>/dev/null || true
	as_root chcon -R -t bin_t "$PREFIX/bin" 2>/dev/null || true
	[ -d "$PREFIX/runtime/bin" ] && as_root chcon -R -t bin_t "$PREFIX/runtime/bin" 2>/dev/null || true
}

# Installs the small tools the installer uses when a minimal system lacks them.
need_tools() {
	missing=""
	for t in "$@"; do
		if ! have "$t"; then
			case "$t" in
				awk) missing="$missing gawk" ;;
				*) missing="$missing $t" ;;
			esac
		fi
	done
	[ -z "$missing" ] && return 0
	say "Installing$missing"
	if have apt-get; then
		as_root apt-get update -qq && as_root env DEBIAN_FRONTEND=noninteractive apt-get install -y -qq $missing
	elif have dnf; then
		as_root dnf install -y -q $missing
	elif have yum; then
		as_root yum install -y -q $missing
	elif have zypper; then
		as_root zypper --non-interactive install $missing
	elif have pacman; then
		as_root pacman -S --noconfirm --needed $missing
	elif have apk; then
		as_root apk add --no-cache $missing
	elif have xbps-install; then
		as_root xbps-install -Sy $missing
	elif have emerge; then
		as_root emerge --quiet --noreplace $missing
	elif [ "$(uname -s)" = OpenBSD ]; then
		as_root pkg_add -I $missing
	elif [ "$(uname -s)" = NetBSD ]; then
		ensure_pkgin && as_root "$(command -v pkgin)" -y install $missing
	elif have pkg; then
		as_root env ASSUME_ALWAYS_YES=yes pkg install -y $missing
	else
		die "please install$missing and run this again"
	fi
}

make_workdir() {
	for base in "${TMPDIR:-/tmp}" /var/tmp "$HOME"; do
		if [ -d "$base" ] && [ -w "$base" ]; then
			d="$(mktemp -d "$base/jtak-install.XXXXXX" 2>/dev/null)" && { echo "$d"; return; }
		fi
	done
	die "no writable temporary folder found"
}

main() {
	OS="$(detect_os)"
	ARCH="$(detect_arch)"
	WORK="$(make_workdir)"
	trap 'rm -rf "$WORK"' EXIT INT TERM

	target="$OS-$ARCH"
	if [ "$OS" = linux ] && is_musl; then
		target="linux-musl-$ARCH"
	fi
	case "$target" in
		linux-x64 | linux-aarch64 | linux-ppc64le | linux-s390x | linux-riscv64 | linux-musl-x64 | linux-musl-aarch64 | macos-x64 | macos-aarch64) bundled=1 ;;
		*) bundled=0 ;;
	esac

	archive="$WORK/jtak.archive"
	if [ -n "${JTAK_ARCHIVE:-}" ]; then
		[ -f "$JTAK_ARCHIVE" ] || die "JTAK_ARCHIVE does not exist: $JTAK_ARCHIVE"
		cp "$JTAK_ARCHIVE" "$archive"
		case "$JTAK_ARCHIVE" in
			*portable*.tar.gz) bundled=0; tarball=1 ;;
			*portable*) bundled=0 ;;
			*) bundled=1 ;;
		esac
	else
		if [ -n "${JTAK_VERSION:-}" ] && [ "$JTAK_VERSION" != latest ]; then
			TAG="$TAG_PREFIX${JTAK_VERSION#v}"
		else
			TAG="$(latest_tag || true)"
		fi
		[ -n "$TAG" ] || die "could not find a JTAK Server release at https://github.com/$REPO/releases"
		version="${TAG#"$TAG_PREFIX"}"
		base="https://github.com/$REPO/releases/download/$TAG"
		download "$base/SHA256SUMS" "$WORK/SHA256SUMS" || die "could not download SHA256SUMS"
		if [ "$bundled" = 1 ] || grep -q " \*\{0,1\}jtak-$version-$target.tar.gz\$" "$WORK/SHA256SUMS"; then
			bundled=1
			asset="jtak-$version-$target.tar.gz"
		elif grep -q "jtak-$version-portable.tar.gz" "$WORK/SHA256SUMS"; then
			asset="jtak-$version-portable.tar.gz"
			tarball=1
		else
			asset="jtak-$version-portable.zip"
		fi
		say "Downloading JTAK Server $version for $target"
		download "$base/$asset" "$archive" || die "download failed: $base/$asset"
		need_tools awk
		want="$(awk -v a="$asset" '{n = $2; sub(/^\*/, "", n); if (n == a) { print $1; exit } }' "$WORK/SHA256SUMS")"
		[ -n "$want" ] || die "no checksum published for $asset"
		got="$(checksum_of "$archive")"
		[ -n "$got" ] || die "no SHA-256 tool found to check the download"
		[ "$got" = "$want" ] || die "checksum mismatch for $asset"
	fi

	mkdir -p "$WORK/x"
	if [ "$bundled" = 1 ] || [ "${tarball:-0}" = 1 ]; then
		need_tools tar gzip
		tar xzf "$archive" -C "$WORK/x"
	elif have unzip; then
		unzip -q "$archive" -d "$WORK/x"
	elif have bsdtar; then
		bsdtar xf "$archive" -C "$WORK/x"
	elif have python3; then
		python3 -I -m zipfile -e "$archive" "$WORK/x"
	else
		die "unzip is required on this platform"
	fi
	src=""
	for d in "$WORK/x"/*/; do
		[ -d "$d" ] && src="${d%/}" && break
	done
	[ -n "$src" ] && [ -f "$src/lib/jtak-server.jar" ] || die "the archive does not contain JTAK Server"
	chmod 755 "$src/bin/jtak"

	if [ "$bundled" = 0 ]; then
		if ! system_java >/dev/null; then
			install_java || die "Java $MIN_JAVA or newer is needed on $target and none could be installed automatically; install it and run this again"
		fi
		j="$(system_java)" || die "Java $MIN_JAVA or newer is needed on $target; install it and run this again"
		say "Using $("$j" -version 2>&1 | head -n 1)"
		mkdir -p "$src/runtime/bin"
		ln -s "$j" "$src/runtime/bin/java"
		"$src/runtime/bin/java" -version >/dev/null 2>&1 || die "the Java runtime at $j does not start"
	fi

	"$src/bin/jtak" version >/dev/null || die "the downloaded program does not run on this system ($target)"

	parent="$(dirname "$PREFIX")"
	if ! as_root mkdir -p "$parent" 2>/dev/null || ! as_root sh -c "touch '$parent/.jtak-probe' && rm -f '$parent/.jtak-probe'" 2>/dev/null; then
		PREFIX="/var/opt/jtak"
		parent="/var/opt"
		as_root mkdir -p "$parent"
	fi
	as_root rm -rf "$PREFIX.new" "$PREFIX.old"
	as_root cp -R "$src" "$PREFIX.new"
	if [ -d "$PREFIX" ]; then
		as_root mv "$PREFIX" "$PREFIX.old"
	fi
	as_root mv "$PREFIX.new" "$PREFIX"
	as_root rm -rf "$PREFIX.old"
	label_selinux
	for bindir in /usr/local/bin /usr/bin; do
		if as_root ln -sf "$PREFIX/bin/jtak" "$bindir/jtak" 2>/dev/null; then
			break
		fi
	done

	say "Installed JTAK Server $(cat "$PREFIX/VERSION") into $PREFIX"
	set -- "$@"
	[ -n "${JTAK_ADDRESS:-}" ] && set -- "$@" --address "$JTAK_ADDRESS"
	[ -n "${JTAK_TAILSCALE:-}" ] && set -- "$@" --tailscale "$JTAK_TAILSCALE"
	[ -n "${JTAK_TAILSCALE_HOSTNAME:-}" ] && set -- "$@" --tailscale-hostname "$JTAK_TAILSCALE_HOSTNAME"
	[ -n "${JTAK_ZEROTIER:-}" ] && set -- "$@" --zerotier "$JTAK_ZEROTIER"
	as_root "$PREFIX/bin/jtak" install "$@"
}

main "$@"
