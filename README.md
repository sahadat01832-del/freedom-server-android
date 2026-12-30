# Freedom Server (PumpkinPocket) — Android

Two APKs from one codebase:

| APK | Package ID | Role |
| --- | --- | --- |
| Freedom Server — Main Hub (`hubArm64` / `hubArmv7`) | `org.pumpkinpocket.hub` | Minecraft hosting, launcher security API `:7777`, web panel `:8088`, node control center ("Nodes" tab) |
| Freedom Server — Node (`nodeArm64` / `nodeArmv7`) | `org.pumpkinpocket.node` | Full hosting clone, no launcher icon/features, dials out to the hub automatically |

Both keep the same app name "Freedom Server" and icon. Release builds are signed with a stable release keystore (`FREEDOM_KEYSTORE_PATH` / `FREEDOM_KEYSTORE_PASSWORD` / `FREEDOM_KEY_ALIAS` / `FREEDOM_KEY_PASSWORD`; local builds without one fall back to the debug key).

## Build configuration (secrets)

Baked build values come from (in order): environment variables, Gradle `-P` properties, or `freedom-build.properties` (never commit this file).

| Key | Env var | Meaning |
| --- | --- | --- |
| `freedom.mainUrl` | `FREEDOM_MAIN_URL` | Public base URL of the hub's `:7777` tunnel (baked into node APKs) |
| `freedom.tunnelSecret` | `FREEDOM_TUNNEL_SECRET` | Shared secret (32+ chars), same for hub and node builds |
| `freedom.githubConfigUrl` | `FREEDOM_GITHUB_CONFIG_URL` | Public GitHub Pages JSON with fallback hub URLs |
| `freedom.handshakeSecret` | `FREEDOM_HANDSHAKE_SECRET` | Hub launcher handshake secret (blank = generated per install) |
| `freedom.legacyHandshakeSecret` | `FREEDOM_LEGACY_HANDSHAKE_SECRET` | Legacy launcher secret accepted for compatibility (hub only) |

See `freedom-build.properties.example`. Node builds fail with a clear error if `mainUrl` or `tunnelSecret` is missing.

## Build locally

```bash
cd android
./gradlew :app:testHubArm64DebugUnitTest :app:testNodeArm64DebugUnitTest
./gradlew :app:assembleHubArm64Release :app:assembleNodeArm64Release :app:assembleHubArmv7Release :app:assembleNodeArmv7Release
```

APKs land in `app/build/outputs/apk/<flavor>/release/`.

## Build on GitHub Actions

The workflow `.github/workflows/build-apks.yml` builds all four release APKs and uploads them as the `freedom-server-apks` artifact.
Repository secrets required: `FREEDOM_MAIN_URL`, `FREEDOM_TUNNEL_SECRET`, `FREEDOM_GITHUB_CONFIG_URL`, `FREEDOM_HANDSHAKE_SECRET` (optional), `FREEDOM_LEGACY_HANDSHAKE_SECRET` (optional), plus signing: `FREEDOM_KEYSTORE_B64` (base64 of the JKS), `FREEDOM_KEYSTORE_PASSWORD`, `FREEDOM_KEY_ALIAS`, `FREEDOM_KEY_PASSWORD`.
Native engines (`libpumpkin.so`, `libplayit.so`, `libpocket_core.so`) are downloaded from the `native-v0.4.0` release because `libpumpkin.so` is larger than GitHub's 100 MB file limit.

## Web panel login and sessions

- Login uses challenge-response: the browser derives `PBKDF2-HMAC-SHA256(PIN, salt, 12000, 256)` and answers a one-time nonce with HMAC-SHA256. The PIN is never sent over the wire and not stored in the browser.
- Sessions are HttpOnly, SameSite=Strict cookies (30 min idle timeout, 12 h max). State-changing cookie requests require the `X-Requested-With: FreedomPanel` header.
- Failed logins are rate-limited and locked out.
- Node panel from hub "Open Panel" uses a one-time 60 s ticket exchanged for a path-scoped tunnel session cookie; the tunnel secret never appears in browser URLs.

## Hub credentials

- `security_config.json` is created with a random admin password (24 chars) and a strong handshake secret (`freedom.handshakeSecret` or random 40 chars). Old weak defaults are rotated automatically and the old file is kept as `security_config.json.bak`.
- View/rotate them in the hub web panel: **Nodes → Hub Credentials**.
- Existing launchers stay compatible while "Accept old launcher handshake secret" is ON. After rebuilding the launcher with `FREEDOM_HANDSHAKE_SECRET` set to the new hub handshake secret, turn the toggle OFF.

## Playit.gg setup (owner, in Playit dashboard)

- TCP tunnel → hub phone port `7777` (launcher API + node tunnel). Put its public address in `freedom.mainUrl`.
- TCP tunnel → hub phone port `8088` (remote web panel).
- Each node uses its own Playit account/tunnels for Minecraft game ports; game traffic never goes through the hub.

## GitHub Pages address backup (no secrets)

Publish `nodes.json` to `https://sahadat01832-del.github.io/freedom-smp-config/nodes.json`:

```json
{"schema_version":1,"hub_url":"http://YOUR-HUB-TUNNEL.tun.ply.gg:PORT","hub_urls":["http://YOUR-HUB-TUNNEL.tun.ply.gg:PORT"],"updated_at":"2026-01-01T00:00:00Z"}
```

Use the hub panel's Hub Credentials card to generate the JSON and exact `gh api` command, or run `scripts/publish-nodes-config.sh <url>`.
Nodes try the baked URL first, then GitHub Pages after repeated failures, and remember the working URL.

## Always-on node

- Node starts a persistent foreground service (partial wake lock) on first app open and on boot (`BOOT_COMPLETED`, `MY_PACKAGE_REPLACED`), even with Minecraft stopped.
- Notification text is neutral ("Freedom Server", server state). The notification Stop button stops the Minecraft server only; the service and outbound agent stay alive.
- Battery optimization exemption is requested on first node launch. If the user swipes the task away, the service re-arms itself.
