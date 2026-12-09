# Fluid handler probes

Two probe mods for `run/compat/fluid-head-gate.py`, only staged in isolated gate worlds.

`src/` is a NeoForge driver. It exercises:
- in the vanilla+capture world (`fabric-api` + `forbricfluidcapture`): fabric-block-api's `FluidFlowEvents` veto
  (fabric-api 0.161.0+, block-api 3.1.0), NeoForge's `BlockEvent.FluidPlaceBlockEvent` firing and state override on
  neighbour changes, and the Fabric capture probe below;
- in the separate Create Fly world (`fabric-api` + `create-fly`, without `forbricfluidcapture`): Create Fly's lava +
  honey reaction and native Fabric HEAD mixin ordering (`create.mixins.json` runs its own `FluidInteractionRegistry`
  ahead of `fabric-block-api`'s veto, verified on native Fabric 0.19.5).

It writes `fluid-head-probe.json`.

`capture/` is a Fabric mod: a reaction inside vanilla's `shouldSpreadLiquid`, at its first `setBlockAndUpdate`, with
five of the method's locals captured (`CAPTURE_FAILSOFT`, the shape of a nether mod's blue obsidian) — over gold, lava
that would become obsidian becomes crying obsidian — and a HEAD hook that counts entries into the method for a lava cell
over gold. It reports both counts through system properties the driver reads.

Vanilla asks `shouldSpreadLiquid` in both `onPlace` and `neighborChanged`; NeoForge's `neighborChanged` asks its fluid
interaction registry instead, so without `MixinFluidReactionAdapter`, which asks vanilla's method again there (and
routes vanilla's reaction placements in `shouldSpreadLiquid` through `EventHooks.fireFluidPlaceBlockEvent` post-Mixin),
the handlers run on placement alone.
