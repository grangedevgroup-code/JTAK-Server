<img src="docs/logo.png" alt="JTAK logo" width="160">

A TAK server written in Java. ATAK, iTAK, WinTAK and TAKX connect to it the same way they connect to the official TAK Server: streaming CoT over TLS, TCP and UDP, certificate enrollment, data packages and the Marti REST API.

It has no third-party runtime dependencies. Release archives include a trimmed Java runtime, so nothing else needs to be installed.

![Situation map with units and markers](docs/screenshots/map.jpg)

| | |
| --- | --- |
| ![Tools menu](docs/screenshots/tools.jpg) | ![Federation page with v1 and v2 links](docs/screenshots/federation.png) |
| ![Missions](docs/screenshots/missions.png) | ![Chat](docs/screenshots/chat.png) |

<img src="docs/screenshots/phone-map.jpg" alt="Situation map on a phone" width="260">

## Features

**TAK clients**
- Streaming CoT over TLS with client certificates, plain TCP, UDP and multicast, with TAK protocol v1 (protobuf) negotiation and the `/takproto/1` WebSocket
- Routing by group, latest positions sent to devices as they connect, reachability and contact lists, QoS and rate limits
- Certificate authority built in: enrollment on 8446, certificate packages, revocation, Let's Encrypt for the web certificate
- Connection data packages, QR codes for ATAK, TAKX and iTAK, and one-time download links
- Device profiles, data packages and Enterprise Sync, iconsets, map layers, KML, the Marti REST API (every operation in the official TAK Server API definition)
- An OpenAPI 3.1 description of every route at `/api/openapi.json` and `/v3/api-docs`, generated from the route table, for any signed-in account

**Collaboration**
- A situation map with ATAK's point dropper: 2525 markers, mission points, spot map, vehicle models, reference points and uploaded icon sets, drawn the way ATAK draws them
- Drawing on the map for every connected device: rectangles, polygons, lines, freehand, circles, ellipses, range rings, range and bearing lines from true, magnetic or grid north, routes with named waypoints, and BP/HA boxes, with editing afterwards
- Map tools: go to an MGRS or latitude and longitude, MGRS readout and scale bar, tracks, Google, Esri, OpenStreetMap and your own base maps, casualty report details, attached photos, a searchable list of units and markers, and full screen
- Missions (Data Sync) with files, logs, keywords, roles, invitations, passwords, subscriptions and mission tokens
- GeoChat with store and forward, emergency alerts with repeating, ExCheck checklists, CI-TRAP incident reports, image annotation
- Live video: RTSP and RTMP ingest, viewing in the browser, recording, and video feeds shared to devices
- Calls in the browser (WebRTC with a built-in TURN server) and a Mumble-compatible voice server with a channel per group
- Bridges to Telegram and Meshtastic (MQTT), data feeds and inputs, injectors, plugin message interceptors

**Accounts and security**
- Users and groups from the dashboard, UserAuthenticationFile.xml import, LDAP and Active Directory, OpenID Connect, OAuth tokens, API tokens
- Self-registration by email with approval, and two-factor sign-in
- Data retention, backups, an event log, message search, device history, Prometheus metrics and CloudWatch

**Servers working together**
- Federation v1 and v2 (gRPC) in both directions, incoming and outgoing, with group maps, hop limits, mission federation and token sign-in
- A federation hub with rules for which servers and groups may talk to each other
- Server links that join two JTAK servers with one code, and clustering for more than one server behind one address

**Running it**
- Web dashboard for everything above, in light and dark themes, on desktop and phone
- Server plugins in any language, official TAK Server plugins through the optional plugin host, and an ATAK plugin update repository
- One-command install on Linux, macOS, Windows and the BSDs, a Docker image, automatic updates and a control service for restarts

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

Prebuilt runtimes:

| System | x64 (amd64) | arm64 | Other |
| --- | --- | --- | --- |
| Linux, glibc | yes | yes | ppc64le, s390x, riscv64 |
| Linux, musl (Alpine) | yes | yes | |
| Raspberry Pi (Pi 3, 4, 5, Zero 2 W with 64-bit Raspberry Pi OS or Ubuntu) | | yes, the Linux arm64 build | |
| macOS | Intel | Apple silicon | |
| Windows 10 and 11 | yes | yes, Windows on Arm | |
| FreeBSD, OpenBSD, NetBSD | yes | yes | |
| DragonFly BSD | yes | | DragonFly has no arm64 port |

On other systems, such as Linux on mips64 and loongarch64, the installer uses the newest Java 21 or later from the system packages and installs one if there is none. 32-bit systems are not supported.


With Docker or Podman, on any 64-bit Linux (x64, arm64, ppc64le, s390x, riscv64), or with Docker Desktop on Windows and macOS:

```sh
docker run -d --name jtak --restart unless-stopped \
  -e JTAK_ADDRESS=tak.example.org -v jtak-data:/var/lib/jtak \
  -p 8089:8089 -p 8087:8087 -p 8087:8087/udp -p 8443:8443 -p 8446:8446 -p 8080:8080 \
  ghcr.io/grangedevgroup-code/jtak-server:latest
docker exec jtak cat /var/lib/jtak/admin-password.txt
```

Set `JTAK_ADDRESS` to the name or address devices use to reach the server; it goes into the server certificate. `compose.yaml` in this repository publishes every port, federation, video, voice and calls included. Run commands from the list below with `docker exec jtak jtak ...`, or with `docker compose exec jtak jtak ...` when the server was started from `compose.yaml`. Calls relayed through the built-in TURN server need `calls.relayAddress` set to the host's public address on the Settings page, or the container on the host network (`--network host`).

### Updates

An installed server checks the [releases of this repository](https://github.com/grangedevgroup-code/JTAK-Server/releases) every hour and installs a newer release on its own. It downloads the release program, checks it against the release's `SHA256SUMS` and its own version number, and hands it to the control service. The control service installs a program only when it is signed with the JTAK release key and is not older than the installed one, then swaps it in and restarts the server and itself. The swap replaces the program in one step after writing it to disk, so a crash or reboot during an update leaves the old or the new version, and an update that did not finish is tried again at the next check. The Updates panel on the Server status page turns this off, limits installs to one hour of the day, or installs a release by hand; the Server control panel installs a downloaded `jtak-server-VERSION.jar` with its `.sig` file. To install your own build or go back to an older release, run `sudo jtak update FILE.jar` on the server. In `config.json` the settings are `updates.auto` (true or false) and `updates.hour` (0 to 23, or -1 for any hour). Docker containers do not update themselves: pull the new image and recreate the container. Servers on 0.1.66 or older must move to a newer release once with the install command, not the Install button: their control service leaves the new program unreadable to the server.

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
| 8554, 1935 | Live video over RTSP and RTMP; watching and publishing need a JTAK user name and password, as in `rtsp://USER:PASSWORD@HOST:8554/PATH` (the addresses in ATAK's video list already carry a pass to watch, which lasts 7 days), unless `video.anonymousRead` or `video.anonymousPublish` is true in `config.json` |
| 8000, 8001 UDP | Pictures of cameras that publish over RTSP with UDP |
| 64738 | Voice (Mumble clients), TCP and UDP |
| 3478 UDP, 49160-49200 UDP | TURN relay for calls |

The installer and the control service open these ports in the firewall when they are in use. Settings live in `config.json` in the data folder (`/var/lib/jtak` on Linux, `%ProgramData%\JTAK` on Windows), and federation settings in `federation.json` next to it.

Every listening port closes a connection that has not finished its TLS handshake or sign-in within `limits.handshakeTimeoutSec` (60 seconds by default). On the HTTP ports this allowance also covers each request head. `limits.maxConnections` caps the open connections across all ports. The default of 0 follows the system's open file limit and the server's memory. It keeps a quarter of the open files free, at most 1024 descriptors, for stores, logs and outgoing links, so a limit of 1024 admits 768 connections. It also admits no more than about 3,600 connections for each gigabyte of Java memory (a quarter of the computer's memory unless Java is started with `-Xmx`), and no more than half of them without a sign-in. -1 removes the cap. In a container with a memory limit the system's network buffers count too, so the server keeps them small there. A single large upload or download over a slow, distant link takes longer there; on a local network it makes no difference. When the server is full, a new connection takes the place of one that nobody has signed in on, starting with the one that has been silent the longest, if that was at least 5 seconds. `limits.maxConnectionsPerAddress` caps the connections from one address. It is off (0) by default because many devices behind one NAT gateway share an address. Size it for the largest group of devices behind one address, at about four connections per device.

Set `hardened` to `true` in `config.json` for deployments that must never carry data or passwords unencrypted. The server then refuses to start, and the dashboard refuses to save settings, while any of these holds, and the refusal names each setting to change:

- anonymous access is on;
- a plain TCP, UDP, multicast or HTTP port is open;
- the HTTPS port accepts callers without a client certificate (`auth.requireClientCert`);
- the certificate package password is still the default;
- video ingest over RTSP or RTMP is on;
- the Meshtastic MQTT broker is listening;
- LDAP, email, the identity provider, Telegram, CloudWatch or the upstream MQTT broker is reached without encryption.

Inputs, server links and outgoing subscriptions must use TLS while it is on. Any other stays closed and shows the reason.

Security events go to `audit/audit-YYYY-MM.jsonl` in the data folder:

- failed sign-ins, lockouts and dashboard sign-ins;
- refused certificates, federates, administrator requests and connections;
- certificates issued and revoked;
- account, group and settings changes;
- command-line commands.

Each line gives the time, the event, the account that acted and its address. It never holds a password, key or token. Only the server's account and administrators can read these files, and the server never deletes them.

Federation v1 carries positions, chat and other events. Federation v2 also carries missions with their files, logs, map layers and data feeds, and data packages sent to people on the other server. Federated servers never delete each other's missions or content unless `allowFederatedDelete` is turned on, and `allowMissionFederation` set to false keeps missions local.

## Federating with other servers

These were tested by connecting JTAK to each server and exchanging positions and chat both ways:

| Server | Protocol | Result |
| --- | --- | --- |
| TAK Server 5.7 | v2, TAK Server connecting to JTAK | Positions, chat and new missions go both ways |
| TAK Server 5.7 | v2 and v1, JTAK connecting to TAK Server | Positions and chat go both ways |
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
jtak restore BACKUP.zip
jtak uninstall
```

Run these on the server computer whether or not the server is running; a running server carries out the change itself, so it takes effect at once.

`jtak restore` goes back to a backup from the dashboard's Backup page and restarts the server. The data it replaces stays in a folder named `replaced-DATE` in the data folder. With Docker, copy the backup into the container, run the command there and restart the container:

```sh
docker cp jtak-backup.zip jtak:/tmp/ && docker exec jtak jtak restore /tmp/jtak-backup.zip && docker restart jtak
```

`jtak package` makes a connection data package that clients import directly. `enroll` packages ask for a user name and password instead of carrying a certificate.

Give each server its own host name or address. ATAK stores certificates by address, so two servers at one address with different ports overwrite each other's. If enrollment fails, delete that server's entry in ATAK before importing the package again.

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

An optional `plugin.json` in the plugin folder gives a version, description, a settings form (`settings`: key, label, type of text, number, bool, select or secret) and `"http": true` for a web page. That page is served under `/plugins/NAME/` to signed-in users and appears in the tools menu. The request carries `X-JTAK-User`, `X-JTAK-Admin` and `X-JTAK-Groups`, never the user's cookie or password. Group names are separated by commas, and a comma, a percent sign or a letter outside ASCII inside a name is percent-encoded. Plugins run with the server's rights and can act through their account, so install only plugins you trust.

A plugin can also inspect messages before they are delivered: it opens a WebSocket to `/api/plugins/intercept?types=a-f`, receives each matching event as `{"id", "xml", "type", "uid", "source"}` and answers `{"id", "action": "keep" | "drop" | "replace", "xml"}`. Messages pass unchanged if it does not answer in time.

## TAK Server plugins

Plugins built for the official TAK Server (jars using the `tak.server.plugins` SDK) run unchanged in the JTAK plugin host, an optional download kept separate so the server itself stays free of third-party libraries. To use it:

1. Unzip `jtak-plugin-host-VERSION.zip` from the release into the `plugins` folder of the data folder. It creates `plugins/tak-plugins`.
2. Put plugin jars in `plugins/tak-plugins/lib` and each plugin's settings in `plugins/tak-plugins/conf/plugins/CLASSNAME.yaml`, as on the official server.
3. On the server computer, run `jtak plugin add tak-plugins --admin -- java -jar jtak-plugin-host.jar`. Run as root, it also makes the server's account the owner of the `plugins` folder.

Senders, receivers and interceptors work as they do on the official server, and so do the plugin data endpoints under `/Marti/api/plugins/CLASSNAME/submit`, the file, mission and data feed APIs, and starting and stopping plugins from the Server plugins page or `/Marti/api/plugins/info`. A message a plugin sends without groups goes to `__ANON__`. Plugins that start external programs or expect files under `/opt/tak` need those paths to exist on the JTAK computer.

## ATAK plugins

The ATAK plugins page is an update repository for ATAK. Upload APKs there and set ATAK's update server to `https://HOST:8443/api/packages`. APKs marked for enrollment or connection are sent to devices with their profile.

## Build

Needs JDK 25.

```sh
./gradlew test jar
./gradlew fuzzTest
sh scripts/package.sh 0.1.0
```

`./gradlew loadTest` connects 300 TLS clients that each report a position every second for 30 seconds and checks that every report reaches every other client. `-Djtak.load.clients=1000 -Djtak.load.seconds=20` changes its size. On a 4-core desktop that also runs the clients, 300 clients gave a 9 ms p99 latency and 1000 clients delivered every report with a 1.4 s p99.

`ARCHITECTURE.md` maps the source tree and shows where to make common changes. The dashboard scripts are formatted with prettier using `.prettierrc.json`.
