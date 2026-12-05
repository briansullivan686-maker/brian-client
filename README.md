# PathWalker

A client-side Fabric mod template: a config GUI, a JSON-backed config system, a
movable HUD editor and two example modules. Build your own features on top of it.

- Minecraft 26.1 – 26.4 (one jar per version, via Stonecutter)
- Kotlin, Fabric Loom, Java 25
- Mod id `pathwalker`, package `com.brian.pathwalker`

## Using it in game

| Action | How |
| --- | --- |
| Open the config GUI | **Right Shift** (in-game, no screen open), `/pathwalker`, or ModMenu's config button |
| Open the HUD editor | `/pathwalker hud`, or the move icon next to a HUD option in the GUI |
| Toggle a module | Click its ON/OFF pill in the module list |
| Open a module's settings | Click the module's name |
| Change the GUI theme | General → Theme → pick a palette (Midnight is the dark default), optionally set a custom accent colour |

Settings are written to `config/pathwalker/config.json` (inside the game directory)
and loaded on startup.

## Building

```powershell
./gradlew build
```

Jars land in `versions/<mc>/build/libs/`. `./gradlew buildAndCollect` copies all of
them into `build/libs/<mod version>/`.

To run a dev client for one version:

```powershell
./gradlew :26.1:runClient
```

Stonecutter keeps one source tree for all versions. The active version is set in
`stonecutter.gradle.kts` (`stonecutter active "26.1"`); version-specific code uses
`//? if >= 26.2` style comments (see `GuiMixin.java`).

## Folder layout

```
gradle/
  libs.versions.toml           shared deps (Kotlin, Loom, kbus, kontext, cascade)
  26-x.versions.toml           per-Minecraft deps (minecraft, fabric-api, modmenu)
  mod.versions.toml            mod id / name / version / group
src/main/java/com/brian/pathwalker/mixin/
  event/input/KeyboardHandlerMixin.java   posts InputEvent.Keyboard.*
  event/render/GuiMixin.java              posts GuiEvent.Render.* (HUD drawing)
src/main/kotlin/com/brian/pathwalker/
  PathWalker.kt                entrypoint: init order, /pathwalker command
  api/
    messaging/Chat.kt          Chat.info("...") helper
    storage/JsonStore.kt       JSON file under config/pathwalker/
    storage/ResourceAPI.kt     pathwalker:... identifiers (GUI textures)
  config/
    ConfigManager.kt           value map, Observable states, save/load
    data/                      one data class per option type
    dsl/                       the config.switch(...)/slider(...)/... builders
      impl/category/ConfigCategory.kt   sidebar categories
    hud/                       HUD element model, renderer and drag editor
    modmenu/                   ModMenu integration
    theme/Theme.kt             switchable palettes; all GUI colours are read from here
    theme/impl/                Ionic's original Catppuccin Mocha and Rose Pine enums
    ui/                        the Cascade screen: pages and one element per option type
  event/
    core/                      event base class and on<Event> { } helper
    dispatcher/EventDispatcher.kt   Fabric callbacks -> events, Right Shift handler
    impl/                      GuiEvent, InputEvent, TickEvent
  module/
    Modules.kt                 the list of registered modules
    base/Module.kt             base class every module extends
    impl/ThemeModule.kt        theme selector shown under General
    impl/PathWalkerModule.kt   example: every option type + a HUD element
    impl/WaypointManagerModule.kt   second example module (PATHING)
src/main/resources/
  assets/pathwalker/textures/gui/config/   GUI icons
  fabric.mod.json, pathwalker.mixins.json, pathwalker.accesswidener
```

## How to add a new module/option

`PathWalkerModule.kt` declares one of every option type, so copy from it.

### 1. Create the module

```kotlin
package com.brian.pathwalker.module.impl

object MyModule : Module(
    "My Module",                 // name shown in the GUI; key becomes "myModule"
    "What it does (tooltip).",   // description
    ConfigCategory.RENDER,       // sidebar tab
    default = false              // starts disabled
) {
    private val speed by config.slider("Speed", 5, 1, 10)

    init {
        on<TickEvent.Client.End> {
            // only runs while the module is ON
        }
    }
}
```

### 2. Register it

Add it to `module/Modules.kt`:

```kotlin
val all: List<Module> by lazy {
    listOf(
        PathWalkerModule,
        WaypointManagerModule,
        MyModule,
    )
}
```

That is all: the module appears in its category and its values are saved.

### 3. Options

Every option is a delegated property. Reading it always gives the current value;
the GUI writes it and `ConfigManager` saves it. The saved key is
`<moduleKey>.<propertyName>`, so renaming a property resets its saved value.

| Widget | Declaration (from `PathWalkerModule`) | Type |
| --- | --- | --- |
| switch | `config.switch("Loop Path")` | `Boolean` |
| slider | `config.slider("Node Spacing", 3, 1, 10, " blocks")` | `Int` (pass `Double`s and `double = true` for decimals) |
| selector | `config.selector("Path Mode", listOf("Shortest", "Waypoint Order", "Custom"))` | `Int` index |
| multi-selector | `config.multiSelector("Avoid", listOf("Water", "Lava", "Drops", "Mobs"), listOf(0, 1))` | `List<Int>` indices |
| color picker | `config.colorPicker("Path Color", MochaColorScheme.Lavender.argb)` | `Int` ARGB |
| keybind | `config.keybind("Toggle Walker", InputConstants.KEY_P)` | `InputConstants.Key` |
| text input | `config.input("Path Name", "path-{waypoints}", "placeholder")` | `String` |
| button | `config.button("Save Path") { ... }` | runs the lambda on click |
| group | `val render by config.group("Render")`, then `render.switch(...)` | collapsible section |
| information | `config.information("How to use", "text with <#B4BEFE>colors")` | read-only text |
| variables | `config.variables("Variables", listOf("{waypoints}", "{mode}"))` | click-to-copy tokens |
| sound | `config.sound("Alert")`, then `alert.play()` | group with id/pitch/volume |
| HUD | `config.hud("Path Status") { preview { }; constrain { w to h }; render { } }` | movable HUD element |

Add `.description("...")` to any option for a hover tooltip.

Keybinds: compare against key events, as in `PathWalkerModule`:

```kotlin
on<InputEvent.Keyboard.Press> {
    if (keyEvent.key() == toggleKey.value) { ... }
}
```

Changing a value from code: `ConfigManager.update("pathWalker.walkerEnabled", true)`.

### 4. A new category

Add an entry to `ConfigCategory`. `INFO` is the landing page, not a module
category; its text lives in `config/ui/pages/main/ConfigInfoPage.kt`.

### 5. A new option type

1. Data class in `config/data/impl/` implementing `IConfigElementData`.
2. Builder function in `config/dsl/base/ConfigScope.kt`.
3. Default handling in `ConfigFeatureData.option()` and `all()`.
4. UI element in `config/ui/pages/module/elements/` and a branch for it in
   `ConfigModuleSettingsPage.kt`.

## Credits

The config GUI, config system, HUD editor and themes are adapted from
[Ionic](https://github.com/skies-starred/Ionic), and the GUI renders with Cascade.
Both are BSD-3-Clause; see [THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md).
PathWalker is not affiliated with or endorsed by the authors of those projects.
