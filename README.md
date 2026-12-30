# SkimView

Keeps terrain in view while flying fast, even over ungenerated areas. A NeoForge mod for Minecraft 1.21.1.

**[Download on CurseForge](https://www.curseforge.com/minecraft/mc-mods/skimview)**

## What it does

When you fly fast, Minecraft often struggles to load or generate chunks quickly enough. You end up flying over unloaded void while the game stutters waiting for terrain.

SkimView fills that gap:

- **Saved terrain appears sooner.** Chunks already saved on disk are sent to you directly before the game has fully loaded them.
- **Ungenerated areas get preview terrain.** Generated on the fly from the world seed, then swapped out for real chunks as they become ready. At very high speeds, that is usually after you slow down.
- **Preview terrain is solid.** You can land on and collide with it instead of falling through.
- **Less stuttering.** While flying fast, fewer chunks are fully loaded around you, reducing server and game stalls.

The fast-flight features start at about 20 blocks per second, so walking and non-sprinting creative flight won't trigger them.

## Requirements

- Minecraft 1.21.1
- NeoForge 21.1.x

## Installation

Put the jar in the `mods` folder of whichever side runs the world.

- **Singleplayer:** Install it in your game as usual.
- **LAN:** Only the player who opens the world needs it.
- **Multiplayer:** Only the server needs it. Clients don't.

## Compatibility

- **Works with:** Sodium, Lithium, ModernFix, FerriteCore, Distant Horizons, Create, Sable, Create Aeronautics, Better chunk loading, ChunkOpt
- **Not recommended:** C2ME. The game starts, but most SkimView features turn themselves off.

## Good to know

- This is an early version that interacts closely with chunk loading. **Always back up your worlds before using it.**
- Preview terrain includes trees and plants, but they may not match the real chunks exactly. Differences are small in most forests and larger in jungles, bamboo jungles and mangrove swamps.
- Preview terrain has no caves, ores, mobs or structures such as villages (End Cities are the exception). They appear when the real chunks replace it.
- Works in the Overworld and the End by default. Other dimensions can be added in the config, but they are untested.
- Flying over ungenerated areas uses more CPU, and FPS may drop because there is more terrain to draw.
- This mod does not extend your render distance.

## Configuration

`config/skimview-common.toml`. Every option is explained in the file. The most useful ones:

| Option | Default | Description |
|---|---|---|
| `previewTerrain` | `true` | Show preview terrain where nothing is generated yet |
| `previewVegetation` | `true` | Also place trees and plants in it. `false` uses a little less CPU |
| `dimensions` | Overworld, the End | Dimensions in which the mod works |
| `fastSpeed` | `1.25` | Speed that counts as fast, in chunks per second (1 = 16 blocks per second) |
| `previewThreads` | `0` (automatic) | Threads that build preview terrain. Read when a world starts |

`/skimview status` (permission level 2) shows what the mod is doing.

## Building

Requires JDK 21.

```
./gradlew build
```

The jar is written to `dist/`. [Sable](https://github.com/ryanhcode/sable) is an optional integration. It is downloaded from its author's Maven for compiling only and is not included in the jar.

## AI disclosure

The code and this README were created with the help of generative AI.

## License

[0BSD](LICENSE)
