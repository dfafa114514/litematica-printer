# Litematica Printer — UYRTFGER (Fork)

**English** | [简体中文](README.zh-CN.md)

Litematica Printer — UYRTFGER is a client-side Fabric mod that restores Litematica schematics by placing blocks around the player. This fork adds long range placement and mining, multi break, client remote container fetching and TpAura style teleport pathing.

## Fork additions

- **Long range placement / mining**: TpAura style teleport pathing that routes around blocks; optional through-wall teleport for servers that do not pull players back.
- **Multi break**: extra targets are sent as START and kept in the server `failedToMine` queue so they finish in the background.
- **Client remote container fetch**: scans the Litematica selection, teleports to containers, caches their contents, and fetches missing materials on demand with one stack per container for average distribution. Supports a layer mode and a 10-300 block range.
- **Teleport path rendering**: optional green route and yellow target overlay.
- Teleport packets are capped at 20 per tick; longer routes continue on the next tick.

## Download

- GitHub Releases: https://github.com/dfafa114514/litematica-printer/releases
- Accelerated mirror: https://v6.gh-proxy.org/https://github.com/dfafa114514/litematica-printer/releases/download/remote-place-1.21.11/litematica-printer-1.21.11-UYRTFGER.jar

Currently built for Minecraft 1.21.11 (Fabric). Other versions can be built from source with the `TARGET_MC_VERSIONS` environment variable.

## Requirements

- Fabric Loader
- Fabric API
- MaLiLib
- Litematica

## Build

Push to `master`, or run the `build` workflow manually with `mc_versions=1.21.11`.

## License

AGPL-3.0, see [LICENSE.md](LICENSE.md).
