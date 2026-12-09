<img src="docs/logo.png" alt="JTAK logo" width="160">

A TAK server written in Java. ATAK, iTAK, WinTAK and TAKX connect to it the same way they connect to the official TAK Server: streaming CoT over TLS, TCP and UDP, certificate enrollment, data packages and the Marti REST API.

It has no third-party runtime dependencies. Release archives include a trimmed Java runtime, so nothing else needs to be installed.

## Install

Linux, macOS, FreeBSD, OpenBSD, NetBSD and DragonFly BSD:

```sh
curl -fsSL https://github.com/grangedevgroup-code/JTAK-Server/releases/latest/download/install.sh | sh
```

Windows, from an administrator PowerShell:

```powershell
irm https://github.com/grangedevgroup-code/JTAK-Server/releases/latest/download/install.ps1 | iex
```

The installer downloads the archive for your system, checks its SHA-256, installs it, creates the certificate authority and an `admin` user, sets up a service (systemd, OpenRC, runit, sysvinit, the BSD rc.d systems, launchd or a Windows startup task) and opens the firewall (firewalld, ufw, nftables, iptables, pf, ipfw, Windows Firewall or the macOS application firewall). On atomic distributions where /opt is read-only it installs into /var/opt/jtak. Run it again to upgrade. The admin password is printed at the end and saved in the data folder.

Prebuilt runtimes exist for Linux (glibc and musl) on x64, arm64 (including 64-bit Raspberry Pi OS), ppc64le, s390x and riscv64, macOS on Intel and Apple silicon, and Windows x64 (which also runs on Windows on Arm). On other systems, such as the BSDs or Linux on mips64 and loongarch64, the installer uses the newest Java 21 or later from the system packages and installs one if there is none.

## Ports

| Port | Use |
|------|-----|
| 8089 | CoT over TLS with client certificates |
| 8087 | CoT over plain TCP and UDP |
| 8443 | HTTPS API and web dashboard, client certificate or password |
| 8446 | Certificate enrollment with user name and password |
| 8080 | Plain HTTP API and web dashboard |
| 9000 | Federation v1 with other TAK servers, once federation is turned on |
| 9001 | Federation v2 (gRPC), once federation is turned on |
| 9002 | Federation sign-in with a token instead of a certificate, off unless turned on |

The installer and the control service open these ports in the firewall when they are in use. Settings live in `config.json` in the data folder (`/var/lib/jtak` on Linux, `%ProgramData%\JTAK` on Windows), and federation settings in `federation.json` next to it.

Federation v1 carries positions, chat and other events. Federation v2 also carries missions with their files, logs, map layers and data feeds, and data packages sent to people on the other server. Federated servers never delete each other's missions or content unless `allowFederatedDelete` is turned on, and `allowMissionFederation` set to false keeps missions local.

## Federating with other servers

These were tested by connecting JTAK to each server and exchanging positions and chat both ways:

| Server | Protocol | Result |
| --- | --- | --- |
| TAK Server 5.7 | v2, TAK Server connecting to JTAK | Positions, chat and new missions go both ways |
| OpenTAKServer 1.8 | v2, OpenTAKServer connecting to JTAK | Positions and chat go both ways |
| FreeTAKServer 2.2 | v1, FreeTAKServer connecting to JTAK | JTAK's positions and chat reach FreeTAKServer; FreeTAKServer 2.2.1 does not send its own users' traffic to any federate |

Each side has to trust the other's certificate authority. On TAK Server, give the federate at least one inbound and outbound group, or no data flows. FreeTAKServer does not reconnect on its own when the other server restarts, so turn its federation off and on again after a JTAK restart.

## Command line

```
jtak run                         start the server
jtak user add NAME [--admin] [--groups A,B]
jtak user passwd NAME
jtak users import UserAuthenticationFile.xml
jtak package cert --user NAME --out NAME.zip
jtak plugin add NAME [--admin] [--groups A,B] -- COMMAND [ARGS...]
jtak plugin list
jtak plugin del NAME
jtak uninstall
```

`jtak package` makes a connection data package that clients import directly. `enroll` packages ask for a user name and password instead of carrying a certificate.

## Plugins

Server plugins are programs the server starts, restarts if they crash, and gives an account and API token of their own. Put a plugin's files in `plugins/NAME` inside the data folder and register it with `jtak plugin add` on the server computer. Administrators can turn plugins on and off, restart them, read their output and change their settings from the Server plugins page, but only someone on the server computer can choose what program a plugin runs.

A plugin gets these environment variables, also available with the `GOLANGTAKSERVER_` prefix:

| Variable | Value |
| --- | --- |
| `JTAK_TOKEN` | API token for its account, sent as `Authorization: Bearer` |
| `JTAK_URL`, `JTAK_STREAM_URL` | the server's HTTP address and live event WebSocket |
| `JTAK_COT_TCP` | the plain CoT TCP input |
| `JTAK_CA` | the server's CA certificate |
| `JTAK_PLUGIN_DATA` | a folder it can keep files in |
| `JTAK_PLUGIN_SETTINGS` | its settings as JSON |
| `JTAK_PLUGIN_HTTP` | the loopback address to serve a web page on, when it has one |

An optional `plugin.json` in the plugin folder gives a version, description, a settings form (`settings`: key, label, type of text, number, bool, select or secret) and `"http": true` for a web page. That page is served under `/plugins/NAME/` to signed-in users and appears in the tools menu. The request carries `X-JTAK-User`, `X-JTAK-Admin` and `X-JTAK-Groups`, never the user's cookie or password. Plugins run with the server's rights and can act through their account, so install only plugins you trust.

A plugin can also inspect messages before they are delivered: it opens a WebSocket to `/api/plugins/intercept?types=a-f`, receives each matching event as `{"id", "xml", "type", "uid", "source"}` and answers `{"id", "action": "keep" | "drop" | "replace", "xml"}`. Messages pass unchanged if it does not answer in time.

## TAK Server plugins

Plugins built for the official TAK Server (jars using the `tak.server.plugins` SDK) run unchanged in the JTAK plugin host, an optional download kept separate so the server itself stays free of third-party libraries. To use it:

1. Unzip `jtak-plugin-host-VERSION.zip` from the release into the `plugins` folder of the data folder. It creates `plugins/tak-plugins`.
2. Put plugin jars in `plugins/tak-plugins/lib` and each plugin's settings in `plugins/tak-plugins/conf/plugins/CLASSNAME.yaml`, as on the official server.
3. On the server computer, run `jtak plugin add tak-plugins --admin -- java -jar jtak-plugin-host.jar`.

Senders, receivers and interceptors work as they do on the official server, and so do the plugin data endpoints under `/Marti/api/plugins/CLASSNAME/submit`, the file, mission and data feed APIs, and starting and stopping plugins from the Server plugins page or `/Marti/api/plugins/info`. A message a plugin sends without groups goes to `__ANON__`. Plugins that start external programs or expect files under `/opt/tak` need those paths to exist on the JTAK computer.

## ATAK plugins

The ATAK plugins page is an update repository for ATAK. Upload APKs there and set ATAK's update server to `https://HOST:8443/api/packages`. APKs marked for enrollment or connection are sent to devices with their profile.

## Build

Needs JDK 25.

```sh
./gradlew test jar
sh scripts/package.sh 0.1.0
```
