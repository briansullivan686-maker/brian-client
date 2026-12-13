# Void Client

Void Client is a client-side Fabric mod for Minecraft 26.3, with a config GUI from the Brian Client template (open it with Right Shift).

It includes PathWalker, a point-to-point navigator: give it a destination and it finds a safe route and travels it
with normal player inputs (movement keys and mouse look), walking or flying by Aspect of the Void.

## Modules

- **Navigation:** Pathfinding, Rotations
- **Skills:** Sand Miner, Farming, Mithril Miner, Foraging, Tree Overlay
- **Safety:** Failsafes
- **Quality of life:** Auto Sprint, Fullbright, Zoom, Coordinates, FPS and Ping, Hurt Shake, Fire Overlay, Toggle Sneak,
  Inventory Search, Pickup Log, Durability Warning, Clock
- **GUI engine:** menu and inventory actions, with a Buy button beside menus

Many servers do not allow automation. Check a server's rules before using any automated module on it.

## Building

Requires Java 25. Run `gradlew jar`; the jar is written to `build/libs/`. It needs Fabric Loader 0.20.1+ and Fabric API;
Kotlin and the GUI's libraries are bundled in the jar.

The view-turning model of the player's own hand is trained separately and is not part of this repository. Without one,
teleport travel can't turn the view.

## License

CC0 1.0 for Void's own code (LICENSE). The config GUI is adapted from Ionic and draws with Cascade, both BSD-3-Clause:
see THIRD_PARTY_LICENSES.md.
