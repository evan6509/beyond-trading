# Beyond Trading server plugin

A partial Java 25 port for vanilla clients. The same JAR targets Spigot, Paper, Purpur and Folia. It gives ordinary villagers a persistent identity, a short memory for each speaker, local AI dialogue and a few visible gestures. Villagers keep their vanilla trades, inventory, profession and AI.

## Build and install

From the repository root, use JDK 25 and the existing Gradle wrapper.

```sh
./gradlew -p server-plugin build
```

The standalone build uses one Gradle worker and a 768 MiB heap. It does not run Loom or deploy anything. The full build resolves all eight APIs and two Folia development bundles for tests. With dependencies cached, the verification command used in this checkout is

```sh
flock /tmp/evan-mc-ports-build.lock ./gradlew -p server-plugin --offline --no-daemon --max-workers=1 clean build
```

1. With the server stopped, copy `server-plugin/build/libs/beyond-trading-server-0.1.0.jar` into its `plugins/` directory. Use one copy on a Java 25 server. No client installation is required.
2. Start once to generate `plugins/BeyondTrading/config.yml`. By default `enabled: false` leaves villager interactions alone and makes no model requests.
3. Run an OpenAI-compatible model on the same host and network namespace as the server. Configure it for local inference. Set `enabled: true`, review the settings below and restart.
4. In game, run `/bt on`, right-click a villager and try `/bt say What do you grow here?`. Use `/bt inspect` to check familiarity and goal progress. Sneak-right-click for vanilla trading.

## Local model

| Setting | Default | Meaning |
| --- | --- | --- |
| `enabled` | `false` | Server opt-in. Changes require a restart. |
| `backend` | `auto` | On demand, try LM Studio at `127.0.0.1:1234` then vLLM at `127.0.0.1:8000`. Set `lm-studio` or `vllm` to pin one. |
| `model` | empty | First advertised model, or an explicit ID returned by `GET /v1/models`. |
| `api-key` | empty | Use the project's local defaults `lm-studio` and `token-abc123`. A custom bearer token requires a pinned backend. Protect this file. |

Discovery runs on the first explicit request or an administrator's refresh. The plugin caches the catalog, accepts up to 64 simple model IDs and sends a non-streaming `POST /v1/chat/completions` to the chosen backend. It never retries a prompt against a different backend. HTTP uses numeric loopback addresses, bypasses proxies and refuses redirects. There is no configurable remote URL. Check the local server's own forwarding and logging settings.

Use an instruction model that returns a JSON object in the assistant's content, for example

```json
{"dialogue":"I planted carrots this morning.","action":"WAVE","goal":"MAKE_FRIENDS"}
```

Only `dialogue` is required. Output is limited to 512 generated tokens, 64 KiB per HTTP response and 320 displayed characters. Discovery allows three seconds per candidate and completion allows 30 seconds. Both deadlines include receiving the full response body. Automatic refresh searches both local backends for the selected model before offering an alternative catalog. Two background workers accept at most one outstanding request per player with no waiting queue. Failed requests leave villager memory unchanged.

## Commands and permissions

Commands are in-game only. `/bt` aliases `/beyondtrading`. The default `beyondtrading.use` permission permits opting in. Ordinary chat stays in ordinary chat, even with a villager selected.

| Command | Effect |
| --- | --- |
| `/bt on` | Opt in until logout, plugin restart or `/bt off`. Main-hand right-click selects a villager without contacting a model. |
| `/bt say <message>` | Send 1–400 characters to the selected villager and get a private reply. |
| `/bt decide` | Request one structured decision for the selected villager. |
| `/bt inspect` | Show the identity, traits, your familiarity, goal progress and number of saved turns. |
| `/bt forget` | Erase your relationship and turns on this villager and discard any pending reply. |
| `/bt bye` | Clear the selection and stay opted in. |
| `/bt off` | Opt out and return to normal clicks. Saved memories remain. |
| `/ask <message>` | Ask a standalone question without reading or updating any villager memory. |

Administrators with `beyondtrading.admin` (operators by default) also opt in with `/bt on`.

| Command | Effect |
| --- | --- |
| `/bt summon` | Spawn and select a vanilla villager at your location. |
| `/bt action <name>` | Request one gesture without inference. |
| `/model` | Show the current model setting. |
| `/model refresh` | Discover local models again and list IDs. |
| `/model <id>` | Select an advertised model server-wide until restart. Edit the config for persistence. |

The action allowlist is `NONE`, `FACE_PLAYER`, `SOCIALIZE` (happy effect), `WAVE` (arm swing) and `DISAGREE` (head shake). Sleeping villagers skip gestures. Vanilla AI can turn again immediately. Models cannot issue commands, change blocks, grant items or choose arbitrary movement. Goals are per relationship. Friendly gestures advance `MAKE_FRIENDS`, questions advance `SHARE_KNOWLEDGE` and other nonempty messages advance `LEARN_NEWS`. Progress caps at five and resets when the goal changes.

## Memory, privacy and region safety

The villager's persistent data container stores a generated name and traits plus the eight most recently updated relationships, keyed locally by player UUID. Each stores familiarity up to 100, goal progress and three recent exchanges truncated to 140 characters per side. Data follows normal entity saves and disappears with the entity. Selection expires after two minutes of inactivity, checked on use and reply. Remain in the same world within 15 blocks.

Only explicit requests send prompts. Villager prompts contain the generated identity, profession, your own relationship and recent turns, and your current message or the decision instruction. The plugin adds no player names, UUIDs, coordinates, world names, ordinary chat or other speakers' turns. Anything you type into a prompt is included. Commands may appear in server logs or other plugins, and the local inference service may log requests. Memories are readable by server administrators and can persist in backups. Forgetting cannot retract a request already sent or erase external logs.

Spigot delivers results on its main thread. The isolated Paper-family adapter uses the player's entity scheduler, which follows region transfers. Both entities must be locally owned before reading or mutating the villager. Cross-region interactions are skipped. Rejected and retired tasks release plugin state without entity access. Disconnect, opt-out, reselection and forgetting invalidate pending replies.

## Verification and scope

Tested with Temurin 25.0.3+9 and Gradle 9.6.1. Each test JVM uses the packaged JAR and one isolated API. The Spigot loader tests let the API load the JAR itself with a mocked server.

| API | Minecraft 26.2 | Minecraft 26.3 |
| --- | --- | --- |
| Spigot | `26.2-R0.1-20260915.151451-13` | `26.3-R0.1-20261208.093510-12` |
| Paper | `26.2.build.135-stable` | `26.3.build.278-stable` |
| Purpur | `26.2.build.2633-stable` | `26.3.build.2662-stable` |
| Folia | `26.2.build.7-beta` | `26.3.build.31-stable` |

Spigot snapshot JAR SHA-256 values, in version order

- `8c7bd2071d8fb85afa1331b3aa240a8507a73b5f661fa7084edcd06a2d9725f8`
- `41f378819cdcac9cdb773d5573e6cac5f2ad4db93bdd14a4ba9f4575ac0cd4d5`

Tests cover descriptor and bytecode linkage, opt-in and trading, HTTP requests to synthetic loopback mocks, privacy and memory bounds, invalid output, stale results, and both Spigot loader lifecycles. Folia tests compile the matching development bundle's entity scheduler against test-only entity and tick-thread fixtures to exercise migration, retirement and rejection. No game server, real world, live model or player data was used. Live gameplay, rendering, disk saves by a running server and real model quality remain unverified.

This port omits Fabric villager mixins and Markdown import, automatic greetings, public chat interception, trade tracking, autonomous schedules, village coordination, needs, pathfinding, profession work, reasoning controls and the full Fabric command syntax. The plugin only requests decisions during explicit interactions.
