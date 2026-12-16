<p align="center">
  <img src="assets/banner.png" alt="bAuth, login for Paper and Folia. A small gold padlock holds up a green key." width="100%">
</p>

<p align="center">
  <a href="https://github.com/belterr/bAuth/actions/workflows/build.yml"><img src="https://github.com/belterr/bAuth/actions/workflows/build.yml/badge.svg" alt="Build"></a>
  <img src="https://img.shields.io/badge/version-1.1.0-ffc42b" alt="Version 1.1.0">
  <img src="https://img.shields.io/badge/Paper%20%7C%20Folia-26.3%20%7C%2026.4-3c8527" alt="Paper and Folia 26.3, Paper 26.4">
  <img src="https://img.shields.io/badge/Velocity-4.3%2B-6f5fe0" alt="Velocity 4.3 or newer">
  <img src="https://img.shields.io/badge/Java-25-f47a18" alt="Java 25">
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-MIT-8793a8" alt="MIT license"></a>
</p>

<p align="center">
  <b>Free and open-source login plugin for Paper and Folia.</b><br>
  Players log in before they enter the world. Premium and Bedrock players skip the password.
</p>

<p align="center">
  <a href="#install">Install</a> ·
  <a href="#features">Features</a> ·
  <a href="#commands">Commands</a> ·
  <a href="#guides">Guides</a> ·
  <a href="#build">Build</a> ·
  <a href="CHANGELOG.md">Changelog</a>
</p>

## Features

| | What you get |
|---|---|
| **Login before the world** | A dialog asks for the password before the player enters the world. Classic mode with `/login` and `/register` is there too: until they log in, players cannot act, do not see the others nor are seen, and their inventory, health, hunger and experience are not shown. |
| **Accounts** | SQLite, MySQL, MariaDB or PostgreSQL. Passwords hashed with Argon2id. Sessions to rejoin without a password, and a limit of accounts per IP. |
| **Premium players** | `/premium` lets the official launcher join without a password and keeps everyone else off that name. The server stays in offline mode. |
| **Bedrock players** | Players confirmed by Floodgate join without a password (Geyser and Floodgate). |
| **Two-step verification** | An authenticator app, or a code sent by email or Discord, asked on logins from a new IP. A linked email or Discord account also recovers a forgotten password. |
| **Networks** | With Velocity, players log in once and move between servers. |
| **Coming from AuthMe** | Import the accounts and players keep their password; its hash is upgraded on their first login. Plugins written for AuthMe keep working through an optional bridge. |
| **For other plugins** | A public API and PlaceholderAPI placeholders. |
| **Languages** | English and Spanish (`language: en` or `language: es`). |

## Install

1. Download `bAuth-<version>.jar` from the [latest release](https://github.com/belterr/bAuth/releases/latest).
2. Put it in the server's `plugins` folder and start the server.
3. Edit `plugins/bAuth/config.yml` (language, dialog or classic mode, storage) and restart.

The other jars are optional:

| Jar | Where it goes | What it is for |
|---|---|---|
| `bAuth-<version>.jar` | Every server's `plugins` folder | The plugin. The only one you need. |
| `bAuth-Velocity-<version>.jar` | The proxy's `plugins` folder | Networks |
| `bAuth-AuthMeBridge-<version>.jar` | `plugins`, next to bAuth | Plugins written for AuthMe |
| `bauth-api-<version>.jar` | Not installed | Compiling plugins against the API |

> [!NOTE]
> Coming from AuthMe? Keep its folder in `plugins`, remove its jar, and run `/bauth import authme` in the console. Back up the server first.

## Requirements

| | Needs |
|---|---|
| Server | Paper or Folia 26.3, or Paper 26.4, with `online-mode=false`. Other Minecraft versions are not supported: premium login uses the server's own classes. Paper 26.4 is still in alpha, and there is no Folia 26.4 yet. |
| Java | 25 |
| Network (optional) | Velocity 4.3 or newer (4.4 or newer for 26.4 players) with modern forwarding, and a shared MySQL, MariaDB or PostgreSQL database |
| First start | Internet access: the server downloads some libraries (Bouncy Castle, the PostgreSQL driver and Angus Mail) from Maven Central |

## Commands

| Command | Who | What it does |
|---|---|---|
| `/register` `/login` | Players | Classic mode only; the dialog needs no command |
| `/changepassword` | Players | Changes their password |
| `/premium` `/offline` | Players | Turn premium login on or off |
| `/2fa` `/account` | Players | Two-step verification and the linked email or Discord account |
| `/bauth account <name>` | Admins | What an account has linked |
| `/bauth setpassword <name> <password>` | Console | Sets a new password |
| `/bauth unregister <name>` | Console | Deletes an account |
| `/bauth unlink <name> email` | Console | Removes a link a player lost access to (also `discord`) |
| `/bauth import authme` | Console | Brings the accounts from AuthMe |
| `/bauth monitor` | Admins | How long logins, hashes and queries take |

All `/bauth` commands need the permission `bauth.admin`.

## Guides

<details>
<summary><b>Network mode (Velocity)</b></summary>

Put `bAuth-Velocity` in the proxy's `plugins` folder and bAuth on every backend, all with the same account database. On its first start the proxy creates `plugins/bauth/network.key`: copy it to `plugins/bAuth/network.key` on every backend, and set `network.enabled: true` in their `config.yml`. The backends need Velocity modern forwarding (`proxies.velocity` in `config/paper-global.yml`), or bAuth stops them. In the proxy's `plugins/bauth/config.yml`, `auth-servers` lists the servers where players log in. For premium login behind the proxy, set `premium.enabled: true` and fill in the `storage` section (the backends' database) in the proxy's `config.yml`: the proxy then verifies premium players with Mojang, and stays in offline mode for everyone else. Keep `premium.enabled` the same on the proxy and the backends. For Bedrock players, install Geyser and Floodgate on the proxy: bAuth-Velocity tells the backends which players Floodgate confirmed, so the backends do not need Floodgate (they may have it too).

With several backends, turn on `network.redis` on all of them (same Redis, same settings) so they tell each other when an account is deleted or its password replaced: a player on another server is then disconnected too, and no server keeps a session for rejoining with the old password. bAuth speaks to Redis itself (no extra library), with an optional password and TLS. Redis keeps nothing, so a server disconnected from it misses what happens meanwhile; if Redis is down, the servers keep running and connect again when it is back.

</details>

<details>
<summary><b>Premium names and name changes</b></summary>

Instead of `/premium`, premium and offline players can be told apart by the address they join through. With a domain and two addresses pointing to the server (for example `premium.example.com` and `example.com`), set `premium.by-address.enabled: true` and list the premium addresses (regular expressions) in `premium.by-address.premium-addresses`. Players who join through a premium address must be verified by Mojang and join without a password (a new name gets an account without one; an existing account with a password asks for it once, then turns premium). Everyone else, any other address or a numeric IP, joins as offline with a tag added to the name they typed: "Notch" through `example.com` is "Notch+", so an offline player can never take a premium player's name. The tags (`offline-tag`, `premium-tag`) and their `position` (suffix or prefix) can be changed; the offline tag must have a `+` or `-`, which Mojang names never have. Turning it on renames every offline player: their name and UUID change, so they start with a new account and new player data. `/premium` and `/offline` are hidden while it is on. It needs premium login on this server: not in online mode, behind a proxy, or in network mode (yet).

To keep offline players off premium names that have no account yet, without renaming anyone, set `premium.protect-names: true`. When a new name joins, bAuth asks Mojang whether a premium account has it; if so, only the official launcher signed in to that account can take the name, and it gets an account without a password. Other players are told to choose another name. Existing accounts are not affected, and Bedrock players confirmed by Floodgate are never checked. While Mojang cannot answer, new names cannot join (existing accounts can). In network mode the proxy does the checking: set it to the same value in the proxy's `config.yml` and on the backends. It cannot be combined with `premium.by-address`, which already does the same.

With `premium.protect-names` (or names by join address), a premium player who changes their name on Mojang keeps their account: the first time they join with the new name, the account takes it, with the same UUID, data, password and links, and the old name is free. Without it, the new name is a new player; only a change of capitalization is followed. `premium.uuid-type` chooses the UUID of accounts created as premium: `offline` (default, the same as any other player), `mojang` (the Mojang account's own, if your player data comes from an online-mode server) or `random`. Existing accounts, and accounts that turn `/premium` on, always keep their UUID. In network mode the proxy's setting is the one used.

</details>

<details>
<summary><b>API for other plugins</b></summary>

Compile against `bauth-api-<version>.jar` with `compileOnly` (do not shade it) and add `depend: [bAuth]` (or `softdepend`) to your `plugin.yml`.

```java
BAuthApi.get().ifPresent(api -> {
    boolean loggedIn = api.isAuthenticated(player.getUniqueId());
    api.account("Steve").thenAccept(account -> account.ifPresent(info -> getLogger().info(info.name())));
});
```

Events: `BAuthLoginEvent` (once per login, with how the player logged in), `BAuthRegisterEvent` and `BAuthUnregisterEvent` (asynchronous). Every method may be called from any thread; the futures never complete on bAuth's database thread. The API is stable: within a major version it only grows.

</details>

<details>
<summary><b>Plugins written for AuthMe</b></summary>

Put `bAuth-AuthMeBridge-<version>.jar` next to bAuth (same version) and remove AuthMe. Plugins that depend on AuthMe then find it and use AuthMe's API (`AuthMeApi`, version 6.0.1) and events, answered by bAuth. To move AuthMe's accounts, use `/bauth import authme` first.

</details>

<details>
<summary><b>Placeholders</b></summary>

With [PlaceholderAPI](https://github.com/PlaceholderAPI/PlaceholderAPI) installed, bAuth registers its own placeholders, with nothing to download: `%bauth_logged_in%`, `%bauth_registered%`, `%bauth_premium%`, `%bauth_bedrock%`, `%bauth_two_factor%`, `%bauth_email_linked%`, `%bauth_discord_linked%`, `%bauth_registered_date%`, `%bauth_last_login_date%` and `%bauth_version%`. Booleans and dates follow PlaceholderAPI's settings. They never wait for the database, so scoreboards can ask for them as often as they like; a change made outside bAuth's own login and registration shows within 10 seconds.

</details>

<details>
<summary><b>Admin tools</b></summary>

From the console, `/bauth unlink <name> email` (or `discord`) removes a link a player lost access to, and turns off the two-step verification that used it; `/bauth account <name>` shows what is linked.

`/bauth monitor` (permission `bauth.admin`) shows how long bAuth's main operations took, in the last minute and since the server started: database queries and their wait in the queue, password hashes and their wait, and whole logins and registrations, each with the count, the average and the slowest. It also shows the tasks waiting now and the password checks refused because the hashing pool was full. Slow database queries point at the database server; slow hashes or refused checks, at the CPU.

</details>

## Build

```
./gradlew build
```

Needs Java 25. The jars are left in `paper/build/libs`, `velocity/build/libs`, `authme-bridge/build/libs` and `api/build/libs`. `./gradlew :paper:runServer` and `./gradlew :paper:runFolia` start a local server with the plugin, in `paper/run` and `paper/run-folia`; `./gradlew :velocity:runVelocity` starts a proxy.

---

<p align="center">
  <img src="assets/mascot.png" alt="The bAuth padlock waving its key" width="140"><br>
  <sub><a href="LICENSE">MIT license</a> · made by <a href="https://belterr.dev">belterr</a></sub>
</p>
