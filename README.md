# bAuth

Free and open-source authentication plugin for Paper and Folia.

Version 1.0.0. What it does not do yet and its known limits are in [CHANGELOG.md](CHANGELOG.md).

## Features

- **Login before entering the world**, through a dialog, or in classic mode with `/login` and `/register`. In classic mode, until they log in, players cannot act, do not see the others nor are seen, and their inventory, health, hunger and experience are not shown. Classic mode needs no dialog, not even for `/changepassword <current> <new> <new>` and the confirmations with `/password <password>`.
- **Accounts** in SQLite, MySQL, MariaDB or PostgreSQL, hashed with Argon2id. Sessions to rejoin without a password, and a limit of accounts per IP.
- **Premium players** turn on `/premium`: after one more login with their password from the official launcher they join without it, and only the official launcher signed in to that account can use the name. The server stays in offline mode.
- **Bedrock players** confirmed by Floodgate join without a password (Geyser and Floodgate).
- **Two-step verification** with an authenticator app (`/2fa totp`) or a code sent to a linked email or Discord account (`/account`, `/2fa email`, `/2fa discord`), asked on logins from a new IP. A linked email or Discord account also recovers a forgotten password (`/recover`, or the "Forgot password?" button), and linking one can be mandatory (`link.required`).
- **Networks** with Velocity: log in once, then move between servers.
- **Import from AuthMe**: players keep their password, and its hash is upgraded on their first login. Plugins written for AuthMe keep working through an optional bridge.
- **For other plugins**: a public API and PlaceholderAPI placeholders.
- Messages in English and Spanish (`language: en` or `language: es`).

## Requirements

- Java 25
- Paper or Folia 26.3. Other Minecraft versions are not supported: premium login uses the server's own classes.
- `online-mode=false` in `server.properties`
- Internet access on the first start: the server downloads some libraries (Bouncy Castle, the PostgreSQL driver and Angus Mail) from Maven Central
- For a network: Velocity 4.3, with modern forwarding and a shared MySQL, MariaDB or PostgreSQL database

## Install

1. Put `bAuth-<version>.jar` in the server's `plugins` folder and start the server.
2. Edit `plugins/bAuth/config.yml` (language, dialog or classic mode, storage) and restart.

The other jars are optional:

| Jar | Where | For |
|---|---|---|
| `bAuth-Velocity-<version>.jar` | The proxy's `plugins` folder | Networks, see "Network mode" |
| `bAuth-AuthMeBridge-<version>.jar` | `plugins`, next to bAuth | Plugins written for AuthMe |
| `bauth-api-<version>.jar` | Not installed | Compiling plugins against the API |

To move from AuthMe, keep its folder in `plugins` but remove its jar, then run `/bauth import authme` in the console. Back up the server first.

## Build

```
./gradlew build
```

Needs Java 25. The jars are left in `paper/build/libs`, `velocity/build/libs`, `authme-bridge/build/libs` and `api/build/libs`. `./gradlew :paper:runServer` and `./gradlew :paper:runFolia` start a local server with the plugin, in `paper/run` and `paper/run-folia`; `./gradlew :velocity:runVelocity` starts a proxy.

## Network mode

Put `bAuth-Velocity` in the proxy's `plugins` folder and bAuth on every backend, all with the same account database. On its first start the proxy creates `plugins/bauth/network.key`: copy it to `plugins/bAuth/network.key` on every backend, and set `network.enabled: true` in their `config.yml`. The backends need Velocity modern forwarding (`proxies.velocity` in `config/paper-global.yml`), or bAuth stops them. In the proxy's `plugins/bauth/config.yml`, `auth-servers` lists the servers where players log in. For premium login behind the proxy, set `premium.enabled: true` and fill in the `storage` section (the backends' database) in the proxy's `config.yml`: the proxy then verifies premium players with Mojang, and stays in offline mode for everyone else. Keep `premium.enabled` the same on the proxy and the backends. For Bedrock players, install Geyser and Floodgate on the proxy: bAuth-Velocity tells the backends which players Floodgate confirmed, so the backends do not need Floodgate (they may have it too).

With several backends, turn on `network.redis` on all of them (same Redis, same settings) so they tell each other when an account is deleted or its password replaced: a player on another server is then disconnected too, and no server keeps a session for rejoining with the old password. bAuth speaks to Redis itself (no extra library), with an optional password and TLS. Redis keeps nothing, so a server disconnected from it misses what happens meanwhile; if Redis is down, the servers keep running and connect again when it is back.

## API for other plugins

Compile against `api/build/libs/bauth-api-<version>.jar` with `compileOnly` (do not shade it) and add `depend: [bAuth]` (or `softdepend`) to your `plugin.yml`.

```java
BAuthApi.get().ifPresent(api -> {
    boolean loggedIn = api.isAuthenticated(player.getUniqueId());
    api.account("Steve").thenAccept(account -> account.ifPresent(info -> getLogger().info(info.name())));
});
```

Events: `BAuthLoginEvent` (once per login, with how the player logged in), `BAuthRegisterEvent` and `BAuthUnregisterEvent` (asynchronous). Every method may be called from any thread; the futures never complete on bAuth's database thread. The API is stable: within a major version it only grows.

## Plugins written for AuthMe

Put `authme-bridge/build/libs/bAuth-AuthMeBridge-<version>.jar` next to bAuth (same version) and remove AuthMe. Plugins that depend on AuthMe then find it and use AuthMe's API (`AuthMeApi`, version 6.0.1) and events, answered by bAuth. To move AuthMe's accounts, use `/bauth import authme` first.

## Placeholders

With [PlaceholderAPI](https://github.com/PlaceholderAPI/PlaceholderAPI) installed, bAuth registers its own placeholders, with nothing to download: `%bauth_logged_in%`, `%bauth_registered%`, `%bauth_premium%`, `%bauth_bedrock%`, `%bauth_two_factor%`, `%bauth_email_linked%`, `%bauth_discord_linked%`, `%bauth_registered_date%`, `%bauth_last_login_date%` and `%bauth_version%`. Booleans and dates follow PlaceholderAPI's settings. They never wait for the database, so scoreboards can ask for them as often as they like; a change made outside bAuth's own login and registration shows within 10 seconds.

## Names by join address

Instead of `/premium`, premium and offline players can be told apart by the address they join through. With a domain and two addresses pointing to the server (for example `premium.example.com` and `example.com`), set `premium.by-address.enabled: true` and list the premium addresses (regular expressions) in `premium.by-address.premium-addresses`. Players who join through a premium address must be verified by Mojang and join without a password (a new name gets an account without one; an existing account with a password asks for it once, then turns premium). Everyone else, any other address or a numeric IP, joins as offline with a tag added to the name they typed: "Notch" through `example.com` is "Notch+", so an offline player can never take a premium player's name. The tags (`offline-tag`, `premium-tag`) and their `position` (suffix or prefix) can be changed; the offline tag must have a `+` or `-`, which Mojang names never have. Turning it on renames every offline player: their name and UUID change, so they start with a new account and new player data. `/premium` and `/offline` are hidden while it is on. It needs premium login on this server: not in online mode, behind a proxy, or in network mode (yet).

To keep offline players off premium names that have no account yet, without renaming anyone, set `premium.protect-names: true`. When a new name joins, bAuth asks Mojang whether a premium account has it; if so, only the official launcher signed in to that account can take the name, and it gets an account without a password. Other players are told to choose another name. Existing accounts are not affected, and Bedrock players confirmed by Floodgate are never checked. While Mojang cannot answer, new names cannot join (existing accounts can). In network mode the proxy does the checking: set it to the same value in the proxy's `config.yml` and on the backends. It cannot be combined with `premium.by-address`, which already does the same.

With `premium.protect-names` (or names by join address), a premium player who changes their name on Mojang keeps their account: the first time they join with the new name, the account takes it, with the same UUID, data, password and links, and the old name is free. Without it, the new name is a new player; only a change of capitalization is followed. `premium.uuid-type` chooses the UUID of accounts created as premium: `offline` (default, the same as any other player), `mojang` (the Mojang account's own, if your player data comes from an online-mode server) or `random`. Existing accounts, and accounts that turn `/premium` on, always keep their UUID. In network mode the proxy's setting is the one used.

## Timing monitor

From the console, `/bauth unlink <name> email` (or `discord`) removes a link a player lost access to, and turns off the two-step verification that used it; `/bauth account <name>` shows what is linked.

`/bauth monitor` (permission `bauth.admin`) shows how long bAuth's main operations took, in the last minute and since the server started: database queries and their wait in the queue, password hashes and their wait, and whole logins and registrations, each with the count, the average and the slowest. It also shows the tasks waiting now and the password checks refused because the hashing pool was full. Slow database queries point at the database server; slow hashes or refused checks, at the CPU.

## License

MIT. See [LICENSE](LICENSE).
