<p align="center">
  <img src="addon-fabric/src/main/resources/assets/mapmerge/icon.png" alt="mapMerge icon" width="128">
</p>

# mapMerge

Client-side Fabric addon (Kotlin) for **Xaero's World Map** and **Xaero's Minimap**.
It merges several maps of one server, including their waypoints, into a **new** map.

| | Tested with |
|---|---|
| Minecraft | 26.4.1 (Fabric) |
| Xaero's World Map | 1.47.5 (required) |
| Xaero's Minimap | 26.6.4 (optional, no waypoint merge without it) |

## Usage

Xaero's map selection panel on the world map screen gets a **"Merge maps"** button, right below
Xaero's own "Delete" button. It opens a selection of the maps of the current server and the current
dimension (using Xaero's display names). After merging, the new map is available in Xaero's map
selection right away; if that cannot be done safely, the result screen says that reconnecting is
required.

After a successful merge the result screen offers **"Delete source maps"**. It asks for confirmation
and then removes the merged originals the same way Xaero's own "Delete" button does. The backup stays.

## Merge rules

- Region exists in only one map: it is copied unchanged.
- Region exists in several maps: the newest wins, missing tiles (16×16 blocks) are filled from the older
  ones. "Newest" = the file's modification date (the format has no date of its own).
- Cave layers (`caves/<layer>`) are handled the same way.
- Waypoints are collected; duplicates (same name and same position in the same set) are removed, all
  sets are kept.

## Safety

- The merge itself never modifies or deletes originals. Output goes to a working folder that only
  becomes the new map after success. Originals are only removed if you press "Delete source maps"
  afterwards and confirm.
- Before merging, a backup of the source maps, the map configuration and the waypoint files is created
  under `<game folder>/mapmerge/backups/`. Backups are never deleted automatically.
- Before reading, Xaero is asked to save open regions of the active map; mapMerge waits for that.
- The merge runs on its own threads, not on the render thread.
- Overlapping regions that look like different worlds are reported.
- Unknown format version (anything but 8.8) or a file that cannot be read losslessly: it is not merged;
  the newest file is copied unchanged and reported.
- If the Xaero version is outside the tested ranges (`custom.mapmerge.tested` in `fabric.mod.json`), the
  addon stays off with a message instead of crashing. That is why `depends` deliberately has no hard
  version range – it would block the game from starting.

## Structure

| Module | Contents |
|---|---|
| `merge-core` | Merge logic and file format, pure Kotlin without Minecraft or Xaero |
| `xaero-bridge` | The only place that touches Xaero's classes |
| `addon-fabric` | Entry point, button, GUI, progress |

Xaero offers no official API for the World Map. The bridge uses public classes and methods only – no
mixins, no reflection. The button is added through Fabric's screen API.

## Development

```
./gradlew build                          # builds everything, tests included
./gradlew :merge-core:test               # merge logic only
./gradlew :merge-core:generateTestData   # synthetic maps into testdata/xaero/generated
./gradlew :addon-fabric:runClient        # dev instance (folder run/)
```

The finished mod is in `addon-fabric/build/libs/`. Development and testing only ever use
`testdata/xaero` and the dev instance in `run/`, never a real `.minecraft` folder.

## Legal

Xaero's World Map and Xaero's Minimap are "All Rights Reserved". mapMerge

- only uses them as `compileOnly` (and as a runtime dependency of the dev instance) and never packs
  them into the jar – `verifyNoXaeroInJar` fails the build otherwise,
- contains no code and no files from Xaero; the region format is implemented independently,
- does not store the mods in the repository.
