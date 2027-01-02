# SkimView

Keeps terrain in view while flying fast, even over ungenerated areas. A NeoForge mod for Minecraft 1.21.1. The Forge version for 1.20.1 (beta) is on the [`forge-1.20.1`](https://github.com/midorimochi/skimview/tree/forge-1.20.1) branch.

**[Download on CurseForge](https://www.curseforge.com/minecraft/mc-mods/skimview)**

## What it does

Some mods add vehicles that are much faster than anything in vanilla, such as planes. At those speeds, Minecraft often struggles to load or generate chunks quickly enough. You end up flying over unloaded void while the game stutters waiting for terrain.

SkimView fills that gap:

- **Saved terrain appears sooner.** Chunks already saved on disk are sent to you directly before the game has fully loaded them.
- **Ungenerated areas get preview terrain.** Generated on the fly from the world seed, then swapped out for real chunks as they become ready. At very high speeds, that is usually after you slow down.
- **Preview terrain is solid.** You can land on and collide with it instead of falling through.
- **Less stuttering.** While flying fast, fewer chunks are fully loaded around you, reducing server and game stalls.

Made for mods that add fast vehicles. The fast-flight features start at about 20 blocks per second.

## Requirements

- Minecraft 1.21.1
- NeoForge 21.1.x
- **Recommended for players: Sodium.** SkimView gets terrain to you sooner, but your game still has to draw it. Without Sodium, drawing can fall behind when you fly very fast, so terrain shows up late even though it has already arrived. Sodium goes on the client. The server doesn't need it.

## Installation

Put the jar in the `mods` folder of whichever side runs the world.

- **Singleplayer:** Install it in your game as usual.
- **LAN:** Only the player who opens the world needs it.
- **Multiplayer:** Only the server needs it. Clients don't.

## Compatibility

- **Works with:** Sodium, Lithium, ModernFix, FerriteCore, Distant Horizons, Create, Sable, Create Aeronautics, Better chunk loading, ChunkOpt, Noisium, C2ME, Dynamic Trees
- **With Distant Horizons**, the real terrain stays visible while you fly fast, and terrain near you is built before the distant terrain. On a server, this needs SkimView in the player's game too. Without it, Distant Horizons can hide nearby chunks. To avoid that, the player can set `reduceOverdrawWithFastMovement` to `false` in its config.
- **With C2ME**, preview terrain is built a little slower, because the faster method added in 1.2.0 can't be used next to it. How many real chunks are loaded around you is also left to C2ME. Everything else works as usual.
- **Modded dimensions:** SkimView works on its own in every dimension that uses the game's noise-based terrain generator, which most mods do. Twilight Forest and The Aether have extra support. Advent of Ascension, Deeper and Darker and Ad Astra were tested too.

## Good to know

- This is an early version that interacts closely with chunk loading. **Always back up your worlds before using it.**
- Preview terrain includes trees and plants, but they may not match the real chunks exactly. Differences are small in most forests and larger in jungles, bamboo jungles and mangrove swamps.
- Preview terrain shows structures such as villages, outposts and End Cities, including those from most mods and data packs. A structure may show up a moment after the ground. Underground structures are left out.
- Preview terrain has no caves, ores, mobs or chest contents. They appear when the real chunks replace it.
- In modded dimensions, some things may be missing from the preview until the real chunks arrive, such as some Twilight Forest structures and the small clouds of The Aether.
- Superflat worlds and dimensions with a generator of their own are left alone unless you add them to `extraDimensions`. Only saved chunks can be shown early there.
- Flying over ungenerated areas uses more CPU, and FPS may drop because there is more terrain to draw.
- This mod does not extend your render distance.

## Configuration

`config/skimview-common.toml`. Every option is explained in the file. The most useful ones:

| Option | Default | Description |
|---|---|---|
| `previewTerrain` | `true` | Show preview terrain where nothing is generated yet |
| `previewVegetation` | `true` | Also place trees and plants in it. `false` uses a little less CPU |
| `previewStructures` | `true` | Also show structures in it. Read when a world starts |
| `excludedDimensions` | empty | Dimensions in which the mod does nothing |
| `extraDimensions` | empty | Dimensions to add that are not picked up automatically |
| `fastSpeed` | `1.25` | Speed that counts as fast, in chunks per second (1 = 16 blocks per second) |
| `previewThreads` | `0` (automatic) | Threads that build preview terrain. Read when a world starts |

When an update changes the options, NeoForge rewrites the file once and keeps the old one next to it as `skimview-common-1.toml.bak`. You can delete these backups.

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
