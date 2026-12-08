# Sunsun Lantern Pack

Download [Sunsun Lantern Pack 0.1.0-alpha.48](https://github.com/lkjsxc/sunsunlantern/releases/download/v0.1.0-alpha.48/sunsunlantern-0.1.0-alpha.48.mrpack)
from GitHub and import the `.mrpack` as a new instance. Use Java 25.

- **Modrinth App** — Choose **Create instance** → **Upload a modpack** and select the file.
- **Prism Launcher** — Choose **Add Instance** → **Import**, select the file and click **OK**.
- **ATLauncher** — Choose **Instances** → **Import**, select the file, then click **Import** and **Install**.

Prism Launcher asks for confirmation before downloading the Sunsun Lantern jar from this
repository's GitHub release.

The pack targets Minecraft Java 26.3 with Fabric Loader 0.20.1 and starts with Vulkan selected,
8 chunks of normal render distance and 24 chunks of Distant Horizons render distance.
The Sunsun Lantern mod was made primarily with generative AI.

Open **Sunsun Lantern** from Video Settings, the Sunsun Lantern page in Sodium, or **Configure**
in Mod Menu. The pack starts with the **Full** preset and enables multi-bounce lighting on
supported Minecraft 26.3 renderers. Choose **Off** or turn off bounced sunlight to disable it.
Use the settings screen to compare direct
sunlight and shadows near a tree or building and bounced sunlight near a sunlit cave opening.
Allow terrain to rebuild when toggling bounce. Distant Horizons
supplies far terrain and shares the daytime haze with nearby terrain. The pack uses the
game's block clouds.

## Downloads and licences

Each mod is fetched during import. The pack contains the download URLs, file sizes, SHA-1
and SHA-512 hashes, and the default settings.

| Component | Version | Licence | Download and source |
| --- | --- | --- | --- |
| Fabric Loader | 0.20.1 | Apache-2.0 | [Fabric loader metadata](https://meta.fabricmc.net/v2/versions/loader/26.3/0.20.1) · [Source](https://github.com/FabricMC/fabric-loader) |
| Fabric API | 0.168.0+26.3 | Apache-2.0 | [Modrinth](https://modrinth.com/version/MkVuWdxf) · [Source](https://github.com/FabricMC/fabric-api) |
| Mod Menu | 21.0.2 | MIT | [Modrinth](https://modrinth.com/version/Gu63yAGP) · [Source](https://github.com/TerraformersMC/ModMenu) |
| Sodium | 0.9.2 for Fabric 26.3 | PolyForm Shield 1.0.0 | [Modrinth](https://modrinth.com/version/bAZQdGpg) · [Source](https://github.com/CaffeineMC/sodium) |
| Distant Horizons | 3.3.4 for 26.3 | LGPL-3.0-only | [Modrinth](https://modrinth.com/version/TGgEbP9A) · [Source](https://gitlab.com/distant-horizons-team/distant-horizons) |
| Sunsun Lantern | 0.1.0-alpha.48 for 26.3 | Apache-2.0 | [GitHub release](https://github.com/lkjsxc/sunsunlantern/releases/tag/v0.1.0-alpha.48) · [Source](https://github.com/lkjsxc/sunsunlantern/tree/v0.1.0-alpha.48) |

The pack's files are available under [Apache-2.0](../LICENSE). See [NOTICE](../NOTICE).

## Build

From the repository root, run `python3 pack/build.py build/pack`. The archive is built
offline from [the pinned index](modrinth.index.json) and the client overrides.
