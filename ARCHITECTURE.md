# Architecture

JTAK Server is one Java program. It has no third-party runtime libraries: HTTP, TLS, certificates, the TAK protocol, MQTT, video and voice are all in the source tree. The web dashboard is plain JavaScript served from the same jar.

## Layout

| Path | What is there |
| --- | --- |
| `src/main/java/org/jtak/Main.java` | Command line: `run`, `init`, `install`, `user`, `plugin` and the other commands |
| `src/main/java/org/jtak/Server.java` | Creates every part of the server and starts the listeners |
| `src/main/java/org/jtak/Config.java` | Settings, stored as `config.json` in the data folder |
| `cot/` | Parsing CoT XML and TAK protocol streams |
| `net/` | TCP, TLS and UDP listeners, the TURN relay, and `Ports`, which opens every listening port and explains why one could not open |
| `core/` | Routing (`Broker`), connected clients, missions, inputs, subscriptions, video, voice, mesh and other server features |
| `store/` | Storage: latest events and history, sync files, JSON collections on disk |
| `api/` | HTTP routes, one class per area (`MissionRoutes`, `FederationRoutes`, `AdminRoutes`), and `OpenApi`, which describes every route. `MissionRoutes` picks the handler for a mission request, and the other `Mission*` classes hold them |
| `http/`, `http2/` | The HTTP/1.1 and HTTP/2 server, request and response types, the router |
| `auth/` | Users, groups, passwords, tokens, LDAP, OAuth and OIDC |
| `pki/` | The certificate authority, ACME (Let's Encrypt) and certificate encoding |
| `fed/` | Federation with other TAK servers, v1 and v2 |
| `media/`, `voice/`, `mqtt/`, `mesh/`, `proto/` | Video streaming, Mumble voice, the MQTT broker, Meshtastic and protobuf encoding |
| `install/` | Installing the service and firewall rules on each operating system |
| `util/` | Small shared helpers for JSON, XML, CSV, QR codes, host names (`Hosts`), and positions: `Geo`, `Utm`, `Mgrs` and `MagneticField` |
| `src/main/resources/web/` | The dashboard: `app.js` starts it, `pages/` holds one file per page, `app.css` the styles, and the situation map is in the files below |
| `web/mappage.js` | The situation map page: toolbar, readouts, lists and the selected item |
| `web/map.js` | The map itself: tiles, panning and zooming, and drawing points, shapes and tracks |
| `web/geo.js` | Distances, bearings, areas and MGRS, and the text the map shows for them |
| `web/maptools.js`, `web/palettes.js`, `web/drawings.js`, `web/sketch.js` | The tool panel, the point dropper, the drawing tools, and a drawing in progress |
| `web/mapdetails.js` | The rows about a drawing's size and a casualty report |
| `web/takpoints.js`, `web/symbols.js`, `web/vehicles.js` | ATAK's point styles, military symbols and vehicle models |
| `src/test/java/` | Unit and integration tests, run headless with `./gradlew test` |
| `src/fuzz/java/` | Fuzz tests for the parsers, run with `./gradlew fuzzTest` |
| `plugin-host/` | A separate program that runs TAK Server plugins and talks to JTAK over its plugin API |
| `scripts/` | Release packaging and the install scripts for Linux, macOS, BSD and Windows |

## How a CoT message moves

1. `net/StreamServer` accepts a TCP or TLS connection and creates a `core/Client`.
2. `cot/StreamReader` splits the stream into events, which become `CotEvent` objects.
3. `core/Broker.receive` checks the sender, runs preprocessors and filters, and decides who gets the event from its groups, destination and the clients' subscriptions.
4. Each receiving `Client` queues the event and writes it on its own thread.
5. Listeners on the broker also get every routed message; `store/History` saves it, and federation, missions, the cluster, mesh bridges and Telegram forward it where they are configured to.

## How an HTTP request moves

1. `http/HttpServer` (or `http2/Http2` for gRPC) reads the request.
2. `api/Api` checks the login, client certificate or token and the access level.
3. `http/Router` finds the handler registered by one of the `api/*Routes` classes.
4. The handler works with the server's parts through `Server` and returns a `Response`.

## Data folder

Everything the server keeps is in one data folder: `config.json`, the certificate authority, users, history, sync files and the JSON collections. Backups are a copy of that folder.

## Where to make common changes

| Change | Start in |
| --- | --- |
| A new API endpoint | The matching `api/*Routes.java`, in its `register` method; a new class is added in `api/Api.java`. The OpenAPI description picks it up on its own |
| A dashboard page | Its file in `src/main/resources/web/pages/`, listed in `app.js` |
| Who receives a message | `core/Broker.java` |
| A new setting | `Config.java`, then `src/main/resources/web/pages/settings.js` |
| A new listener or port | `Server.java` and `net/`, opening the socket with `Ports.bind` |

## Decisions

| Decision | Why | What it costs |
| --- | --- | --- |
| No runtime dependencies, only the Java standard library | One jar to ship and audit, and no third-party update chain | Protocols such as HTTP/2, protobuf, MQTT, RTSP and QR codes are written here and need their own tests |
| Bcrypt and the Mumble OCB cipher are written here | The JDK has neither, and adding a library would break the rule above | They are checked against published test vectors in `BcryptTest` and `OcbCryptTest`; any change to them needs those tests to pass |
| Data is kept in append-only JSON files in one folder | Easy to back up, inspect and repair without a database server | Large collections are compacted from time to time; a failed write is raised as an error, never ignored |
