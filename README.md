# osrsx-brutus

The **Brutus** plugin for [osrsx](https://github.com/osrsx/osrsx-client). Kills the F2P cow boss Brutus by reading his telegraphed specials and side-stepping them, with a sustained-hover triggerbot for the attack. Provisions its own gear + food, draws an in-world dodge-grid overlay, and shows a floating stats panel (HP, dodges, runtime, XP gained).

Built on the shared [`osrsx-boss-lib`](https://github.com/MrManiacc/osrsx-boss-lib) engine
(declared `requires 'boss-lib:1.0.0'`) — the client auto-installs the library when you install this plugin.

## Install (in-game marketplace)

Open the **Marketplace** panel in the client, search **Brutus**, and click **Install**.

## Build it yourself

```
./gradlew build          # produces build/libs/osrsx-brutus-<version>.jar
./gradlew installPlugin  # copies it into ~/.osrsx/plugins
```

## License

GPL-3.0 (matching the osrsx client).
