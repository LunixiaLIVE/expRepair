# 🔧 expRepair

Use your XP bar to repair your Mending gear, automatically or when you choose.

Server-side. Works in singleplayer and on servers; players don't need to install it.

**Download:** [Modrinth](https://modrinth.com/project/exprepair) | [CurseForge](https://www.curseforge.com/minecraft/mc-mods/exprepair-multi)

## ✨ Features

- 🔁 **Passive repair**: repairs your equipped Mending gear once a second.
- 🖐️ **Manual repair**: repairs the Mending item in your hand when you ask.
- 📉 **XP floor**: passive repair won't spend XP below a level you pick.
- ⚖️ **Same rate as Mending**: 1 XP = 2 durability, up to 8 XP per repair (admins can change it).
- 🛡️ **Admin controls**: server defaults, per-player settings, and switches to turn either mode off.
- 🧩 **For mod makers**: an API to pause repair, for example during PvP.

## ⌨️ How to use

- `/exprepair` (or `/er`) lists every command with clickable buttons.
- `/exprepair passive` or `/exprepair manual` turns a mode on. Only one can be on at a time.
- Manual repair: hold **sneak + sprint** and right-click in the air. Hold right-click to keep repairing.
- `/exprepair threshold <levels>` sets your XP floor. `0` clears it.
- Survival mode only.
- Admins: `/exprepair admin` for server settings, `/exprepair admin <player>` for one player.

Server settings are saved to `config/exprepair.json`, player settings to `config/exprepair/playerdata.json`.

## 🧩 For mod makers

```java
ExpRepairApi.registerBlocker("mymod",
        player -> CombatTracker.inCombat(player),                         // true = pause repair
        player -> Component.literal("Repair is paused while in combat.")); // optional message
```

- Class: `net.lunix.exprepair.api.ExpRepairApi`. Register once, when your mod starts.
- Only call it when the mod `exprepair` is loaded, or call it through reflection.

## 📦 Requirements

- Minecraft 26.4.x, Fabric or NeoForge (one jar).
- Fabric API on Fabric.
- For Minecraft 26.1 to 26.3, use expRepair 1.9.5.

## 🌿 Branches

This `main` branch is docs only. The code for each Minecraft version is on its own branch, with its own `CHANGELOG.md`.

| Branch | Minecraft | Latest | Changelog |
|:--|:--|:--|:--|
| [`multi_26.4`](https://github.com/LunixiaLIVE/expRepair/tree/multi_26.4) | 26.4, 26.4.1 | 1.9.6 | [CHANGELOG](https://github.com/LunixiaLIVE/expRepair/blob/multi_26.4/CHANGELOG.md) |
| [`multi_26.1-3`](https://github.com/LunixiaLIVE/expRepair/tree/multi_26.1-3) | 26.1 to 26.3 | 1.9.5 | [CHANGELOG](https://github.com/LunixiaLIVE/expRepair/blob/multi_26.1-3/CHANGELOG.md) |
| [`multi_1.21.11`](https://github.com/LunixiaLIVE/expRepair/tree/multi_1.21.11) | 1.21.11 | 1.9.4 | [CHANGELOG](https://github.com/LunixiaLIVE/expRepair/blob/multi_1.21.11/CHANGELOG.md) |
| [`multi_1.21.5`](https://github.com/LunixiaLIVE/expRepair/tree/multi_1.21.5) | 1.21.5 to 1.21.10 | 1.9.4 | [CHANGELOG](https://github.com/LunixiaLIVE/expRepair/blob/multi_1.21.5/CHANGELOG.md) |
| [`multi_26.2`](https://github.com/LunixiaLIVE/expRepair/tree/multi_26.2) | 26.2.x | 1.9.4 | [CHANGELOG](https://github.com/LunixiaLIVE/expRepair/blob/multi_26.2/CHANGELOG.md) |
| [`multi_26.1`](https://github.com/LunixiaLIVE/expRepair/tree/multi_26.1) | 26.1 to 26.1.2 | 1.9.4 | [CHANGELOG](https://github.com/LunixiaLIVE/expRepair/blob/multi_26.1/CHANGELOG.md) |

### 🛠️ Building from source

Needs Java 25.

```bash
git clone -b multi_26.4 https://github.com/LunixiaLIVE/expRepair.git
cd expRepair
sh gradlew build    # Windows: gradlew.bat build
```

The jar is in `build/libs/` and runs on both Fabric and NeoForge.

## 🔗 Links

- [Lunixia's Minecraft QOL Mods](https://github.com/LunixiaLIVE/Lunixia-Minecraft-QOL-Mods): the hub for all my mods
- [Discord](https://discord.gg/J9QnJWDFB3)
- [Issues](https://github.com/LunixiaLIVE/expRepair/issues)

## 📄 License

MIT. See [LICENSE](https://github.com/LunixiaLIVE/expRepair/blob/multi_26.4/LICENSE).
