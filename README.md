# JTAK Server

<img src="docs/logo.png" alt="JTAK logo" width="160">

A TAK server written in Java. ATAK, iTAK, WinTAK and TAKX connect to it the same way they connect to the official TAK Server: streaming CoT over TLS, TCP and UDP, certificate enrollment, data packages and the Marti REST API.

It has no third-party runtime dependencies. Release archives include a trimmed Java runtime, so nothing else needs to be installed.

## Install

Linux, macOS and FreeBSD:

```sh
curl -fsSL https://github.com/grangedevgroup-code/JTAK-Server/releases/latest/download/install.sh | sh
```

Windows, from an administrator PowerShell:

```powershell
irm https://github.com/grangedevgroup-code/JTAK-Server/releases/latest/download/install.ps1 | iex
```

The installer downloads the archive for your system, checks its SHA-256, installs it, creates the certificate authority and an `admin` user, sets up a service (systemd, OpenRC, runit, rc.d, launchd or a Windows startup task) and opens the firewall. Run it again to upgrade. The admin password is printed at the end and saved in the data folder.

Prebuilt runtimes exist for Linux (glibc and musl) on x64, arm64, ppc64le, s390x and riscv64, macOS on Intel and Apple silicon, and Windows x64. On other systems the installer uses Java 25 from the system packages.

## Ports

| Port | Use |
|------|-----|
| 8089 | CoT over TLS with client certificates |
| 8087 | CoT over plain TCP and UDP |
| 8443 | HTTPS API and web dashboard, client certificate or password |
| 8446 | Certificate enrollment with user name and password |
| 8080 | Plain HTTP API and web dashboard |

Ports and everything else live in `config.json` in the data folder (`/var/lib/jtak` on Linux, `%ProgramData%\JTAK` on Windows).

## Command line

```
jtak run                         start the server
jtak user add NAME [--admin] [--groups A,B]
jtak user passwd NAME
jtak users import UserAuthenticationFile.xml
jtak package cert --user NAME --out NAME.zip
jtak uninstall
```

`jtak package` makes a connection data package that clients import directly. `enroll` packages ask for a user name and password instead of carrying a certificate.

## Build

Needs JDK 25.

```sh
./gradlew test jar
sh scripts/package.sh 0.1.0
```

## License

BSD Zero Clause. See LICENSE.
