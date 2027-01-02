# SkimView

Keeps terrain in view while flying fast, even over ungenerated areas. A mod for Minecraft 1.20.1 on Forge (and NeoForge 47.1). The NeoForge version for 1.21.1 is on the `main` branch.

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

- Minecraft 1.20.1
- Forge 47.1.3 or newer (47.x), or NeoForge 47.1.x
- **Recommended for players: Embeddium** (Sodium for Forge). SkimView gets terrain to you sooner, but your game still has to draw it. Without it, drawing can fall behind when you fly very fast, so terrain shows up late even though it has already arrived. Embeddium goes on the client. The server doesn't need it.

## Installation

Put the jar in the `mods` folder of whichever side runs the world.

- **Singleplayer:** Install it in your game as usual.
- **LAN:** Only the player who opens the world needs it.
- **Multiplayer:** Only the server needs it. Clients don't.

## Compatibility

- **Tested with:** Embeddium, Canary, Radium, ModernFix, FerriteCore, Create, Valkyrien Skies 2, Eureka, Immersive Aircraft, Distant Horizons, Dynamic Trees, and terrain mods such as Terralith, Tectonic, Lithosphere, Nullscape, Stellarity, Biomes O' Plenty and Oh The Biomes We've Gone
- **With Distant Horizons**, the real terrain stays visible while you fly fast, and terrain near you is built before the distant terrain. On a server, this needs SkimView in the player's game too. Without it, Distant Horizons can hide nearby chunks. To avoid that, the player can set `reduceOverdrawWithFastMovement` to `false` in its config.
- **Valkyrien Skies 2:** ships can fly over and land on terrain that isn't fully loaded yet. Valkyrien Skies 2 doesn't start together with Canary or Radium unless you put `mixin.ai.poi=false` into `config/canary.properties` or `config/lithium.properties`. That is so without SkimView too. Standing on the deck of a fast ship, rather than sitting, can rarely crash the server. That appears to be a bug in Valkyrien Skies 2.
- **With Terralith and Tectonic together**, terrain takes a lot longer to compute on 1.20.1, so little preview terrain can be shown while you fly very fast. The server still stays smooth.
- **Modded dimensions:** SkimView works on its own in every dimension that uses the game's noise-based terrain generator, which most mods do. Twilight Forest and The Aether have extra support.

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

When an update changes the options, Forge rewrites the file once and keeps the old one next to it as `skimview-common-1.toml.bak`. You can delete these backups.

`/skimview status` (permission level 2) shows what the mod is doing.

## Building

Requires JDK 21.

```
./gradlew build
```

The jar is written to `dist/`. Gradle uses a Java 17 toolchain for the mod itself.

## AI disclosure

The code and this README were created with the help of generative AI.

## License

[0BSD](LICENSE)
