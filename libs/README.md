# libs/

This directory is **empty in the repository on purpose**. Placing jars here is optional when Modrinth Maven is reachable, or required for offline builds and optional compile-time integrations.

```
# Both are resolved automatically from Modrinth Maven via gradle.properties, or place local jars here:
libs/xaeroworldmap-forge-1.20.1-1.47.0.jar
libs/xaerominimap-forge-1.20.1-26.4.2.jar
# Optional -- needed only to compile the MCphone integration:
libs/mcphone-1.10.2-1.20.1-forge.jar
```

`libs/*.jar` is in `.gitignore`, so none of them is ever committed.

## Why none are redistributed

- **Xaero's World Map** is closed-source commercial software.
- **MCphone** publishes its own source, but its jar is still its author's to distribute, and this repository is not a mirror of it.

All are `modCompileOnly`: this project is compiled *against* them and never bundles them, so the mod this produces contains no code of theirs.

## Reobfuscation

MinecraftForge 1.20.1 uses SRG names at runtime. `net.neoforged.moddev.legacyforge` compiles against Mojang mappings and runs `reobfJar` to produce the SRG-obfuscated release jar in `build/libs/`.

## Optional integrations

- **MCphone**: When a matching `mcphone-*-1.20.1-forge*.jar` containing `com/november/mcphone/api/client/app/IPhoneApp.class` is present in `libs/`, `compat/mcphone/` and its `META-INF/services` registration are compiled; otherwise they are excluded cleanly.
- **Xaero's Minimap**: Resolved automatically against `xaero_minimap_coordinate` (`forge-1.20.1-26.4.2`) in `gradle.properties`, or overridden by placing a matching Forge 1.20.1 minimap jar in `libs/`. At runtime Xaero's Minimap remains optional; if it is not installed, `map_display_mode = "xaero_minimap"` falls back to the in-HUD map with a log message.
