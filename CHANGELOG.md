# Changelog

## 1.1.0

Adds Minecraft 26.4. The same jar runs on Paper and Folia 26.3 and on Paper 26.4.

- Premium login works on 26.4, which changed how the connection is encrypted at login.
- Networks with 26.4 players need Velocity 4.4 or newer, the first that knows 26.4.
- Paper 26.4 is still in alpha, and there is no Folia 26.4 yet.

## 1.0.0

First release. For Paper and Folia 26.3 on Java 25, and Velocity 4.3 for networks.

### What it includes

- Registration and login in a dialog before entering the world, or in classic mode with `/login` and `/register`.
- Accounts in SQLite, MySQL, MariaDB or PostgreSQL, hashed with Argon2id; sessions; a limit of accounts per IP.
- Premium login without a password, with the server in offline mode: `/premium`, names by join address, protection of premium names, the UUID type, and accounts that follow a premium name change.
- Bedrock players confirmed by Floodgate join without a password.
- Two-step verification with an authenticator app, email or Discord, and password recovery.
- Network mode with Velocity, with optional messages between servers through Redis.
- Import from AuthMe, and an optional bridge for plugins written for AuthMe.
- A public API, PlaceholderAPI placeholders and a timing monitor.

### Not included

- Importers for plugins other than AuthMe.
- Spigot, BungeeCord, Waterfall and Minecraft versions other than 26.3 (26.4 came in 1.1.0).

### Known limits

- In classic mode the client may receive the player's real inventory, health and experience for a moment when joining. Dialog mode is not affected.
- A premium name change is only followed with `premium.protect-names` or names by join address.
- An account that changed its premium name, or that was created with the UUID type `mojang` or `random`, joins with another UUID if it turns premium off with `/offline`, and so without its old player data.
- Names by join address are not available in network mode.
- While Mojang cannot be reached, premium accounts cannot join.
- Redis keeps nothing: a server disconnected from it misses the account changes made meanwhile.
