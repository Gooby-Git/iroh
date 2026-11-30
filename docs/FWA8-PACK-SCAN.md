# FWA-8: pack compat scan for Iroh's block animations (2026-11-29)

Method: `python3 -I tools/anim_compat_scan.py` over the 368 jars (nested jars to depth 2) in `instances/Vulkan/mods`, read-only. Mixin targets come from each class's `@Mixin` annotation (not from constants), method names through the loom mappings. Behaviour claims below were checked with `javap` on the named classes (study only).

## Findings
- `fr/madu59/fwa` references: none in any jar. No pack mod calls the FWA API.
- Pack mods NOT present (no jar): dramaticdoors, Every Compat, lambdynlights, moreculling, cull-fewer-leaves (left with Sodium). continuity 3.0.0 is present.
- No pack mod mixes into `ChestLidController`, `ShulkerBoxRenderer`, `BellRenderer`, `LecternRenderer`, `ClientLevel.sendBlockUpdated` (the only other jar with these is Iroh's own old `iroh-rc-nonrt3.jar`). `LevelChunk.replaceWithPacketData`: modernfix (`missing_block_entities.LevelChunkMixin`, additive `@Inject` at RETURN, no cancel). `LevelChunk.setBlockState`: only Iroh LOD. `ClientPacketListener.handleBlockUpdate/handleChunkBlocksUpdate/handleLevelChunkWithLight`: xaerominimap and xaeroworldmap (observers). `BlockEntityRenderDispatcher`: enhancedblockentities (HEAD, cancels for baked entities), entity_texture_features (`render`/`tryRender`), entityculling and BadOptimizations (`getRenderer`). No door/gate/lever renderer exists in vanilla; mixins on `DoorBlock`/`TrapDoorBlock`/`FenceGateBlock`/`LeverBlock`/`LanternBlock`/`LecternBlock` (dynamiccrosshair, farmersdelight, additionz, supplementaries, aquamirae, immersive-winds) touch interaction or placement, not rendering.

## Behaviour by bytecode
| mod | what it does to the targets | FWA decision |
|---|---|---|
| enhancedblockentities 0.10.2 | `BlockEntityRenderDispatcherMixin.renderOverrides` cancels `render` for baked entities and calls its own override. Chest override reads `LidBlockEntity.getOpenNess` (method_11274), i.e. `ChestLidController.getOpenness`. Shulker override computes the lid from `ShulkerBoxBlockEntity.getProgress` itself; bell override swings from `BellBlockEntity.ticks` with its own `Mth.sin`. | chest easing WORKS WITH it (hook sits on the controller); shulker bob and bell sway are SKIPPED (`AnimCompat.ebeBypasses`); lectern unaffected |
| lootr 1.11.38 | `LootrChestBlockEntity extends ChestBlockEntity` with its own `ChestLidController`, own renderer calls `getOpenNess`: chest easing applies. `LootrShulkerBlockRenderer` is its own renderer (`getProgress`): no bob, harmless. Blocks extend ChestBlock / ShulkerBoxBlock: classified by class. | none needed |
| continuity 3.0.0 | `CtmBakedModel extends ForwardingBakedModel`, transforms through `RenderContext.pushTransform` inside `emitBlockQuads`. `AnimCapture` calls `model.emitBlockQuads` on Iroh's own FRAPI context, so CTM textures apply to the overlay; the section mask (`BuildTask`, before `renderBlock`) runs before any model code. | works with it |
| polaris 0.1.0, terrain_slabs 3.1.2, terrain-slabs-ext | model wrappers for chiselled / slab terrain blocks; none is a door, gate, lever, lantern or chain class. | nothing to do |
| immersive-winds 0.9 | `LanternBlockMixin` makes vanilla lanterns/soul lanterns block entities with a swaying BER and a minimal chunk model, when `enableSwayingLanterns` is true (pack config: false). Both would draw the lantern. | lantern layer yields when the mod is loaded AND the flag is true (`AnimCompat.lanternYields`) |
| dramaticdoors, Every Compat | not in the pack. | door classification is class-first, so their `DoorBlock` subclasses work; blacklist covers unknown custom machinery |
| lambdynlights, moreculling, cull-fewer-leaves | not in the pack. | none |
| fancy fwa config | `config/fwa.json` present, import exists (FWA-1). | none |

## Modded blocks the class pass catches (vanilla ancestor)
FarmersDelight-1.21.1-3.3.6+refabricated.jar: RopeFenceGateBlock<FenceGateBlock
Nether-Descent-Fabric-1.0.8-mc1.21.1.jar: NetherDescentCampfireBlock<CampfireBlock
enderscape-fabric-2.1.0+mc1.21.1.jar: BulbLanternBlock<LanternBlock
friendsandfoes-fabric-4.0.27+mc1.21.1.jar: CopperButtonBlock<ButtonBlock, OxidizableButtonBlock<ButtonBlock
frogi-lib-1.0.0 1.21.1.jar: SpruceTrapdoorOpen<TrapDoorBlock
loot_n_explore-1.0.21-1.21.1.jar: FrozenChainBlock<ChainBlock
lootr-fabric-1.21.1-1.11.38.124.jar: LootrChestBlock<ChestBlock, LootrInventoryBlock<ChestBlock, LootrShulkerBlock<ShulkerBoxBlock, LootrTrappedChestBlock<ChestBlock
mebahel-creatures-draugr-2.1.3-fabric-1.21.1.jar: DraugrChestBlock<ChestBlock
mebahels-api-1.1.5-fabric-1.21.1.jar: BaseChestBlock<ChestBlock
mythrais-5.2.1-1.21.1-fabric-beta5.jar: WroughtIronShortGateBlock<FenceGateBlock
supplementaries-1.21.1-4.0.1-fabric.jar: GoldDoorBlock<DoorBlock, GoldTrapdoorBlock<TrapDoorBlock, IronGateBlock<FenceGateBlock, NetheriteDoorBlock<DoorBlock, NetheriteTrapdoorBlock<TrapDoorBlock
thinner_air-1.0.0+1.21.1.jar: SafetyLanternBlock<LanternBlock

## Raw scan: mixins on FWA targets (jar, mixin class, target, methods)

```
BadOptimizations-2.4.1-1.21.1.jar	fabric.me.thosea.badoptimizations.mixin.renderer.blockentity.MixinBlockEntityRenderDispatcher	BlockEntityRenderDispatcher	<init>,getRenderer
Clavis-FABRIC-0.2.13+1.21.1.jar	it.hurts.shatterbyte.clavis.common.mixin.ChestMixin	ChestBlock	<init>
FarmersDelight-1.21.1-3.3.6+refabricated.jar	vectorwing.farmersdelight.common.mixin.refabricated.FenceGateBlockMixin	FenceGateBlock	<init>
FarmersDelight-1.21.1-3.3.6+refabricated.jar	vectorwing.farmersdelight.common.mixin.HideBlockBreakProgressMixin	BlockRenderDispatcher	<init>,renderBreakingTexture
aquamirae-fabric-1.21.1-7.2.7.jar	dev.obscuria.aquamirae.integration.mixin.MixinLecternBlock	LecternBlock	<init>
dayz-inventory-fabric-1.21.1-1.8.2+mc1.21.1.jar	com.suoim.dayzinventory.mixin.ChestBlockMixin	ChestBlock	<init>
diversity-fabric-1.21.1-2.5.3.jar	xyz.faewulf.diversity.mixin.general.clickThrough.ChestBlockMixin	ChestBlock	
diversity-fabric-1.21.1-2.5.3.jar	xyz.faewulf.diversity.mixin.general.shulkerBoxLabel.ShulkerBoxBlockMixin	ShulkerBoxBlock	<init>
dynamiccrosshair-9.11+1.21.1-fabric.jar	mod.crend.dynamiccrosshair.mixin.block.TrapdoorBlockMixin	TrapDoorBlock	<init>
dynamiccrosshair-9.11+1.21.1-fabric.jar	mod.crend.dynamiccrosshair.mixin.block.DoorBlockMixin	DoorBlock	<init>,type
dynamiccrosshair-9.11+1.21.1-fabric.jar	mod.crend.dynamiccrosshair.mixin.block.LecternBlockMixin	LecternBlock	<init>
dynamiccrosshair-9.11+1.21.1-fabric.jar	mod.crend.dynamiccrosshair.mixin.block.AlwaysInteractableBlockMixin	FenceGateBlock	<init>
dynamiccrosshair-9.11+1.21.1-fabric.jar	mod.crend.dynamiccrosshair.mixin.block.AlwaysInteractableBlockMixin	LeverBlock	<init>
dynamiccrosshair-9.11+1.21.1-fabric.jar	mod.crend.dynamiccrosshair.mixin.block.AlwaysInteractableBlockMixin	BellBlock	<init>
dynamiccrosshair-9.11+1.21.1-fabric.jar	mod.crend.dynamiccrosshair.mixin.block.AlwaysInteractableBlockMixin	ShulkerBoxBlock	<init>
enhancedblockentities-0.10.2+1.21.jar	foundationgames.enhancedblockentities.mixin.BlockEntityRenderDispatcherMixin	BlockEntityRenderDispatcher	<init>
entity_texture_features-7.2.1-1.21-fabric.jar	traben.entity_texture_features.mixin.mixins.entity.misc.MixinBlockEntityRenderDispatcher	BlockEntityRenderDispatcher	<init>,setupAndRender,tryRender
entityculling-fabric-1.10.5-mc1.21.1.jar	dev.tr7zw.entityculling.mixin.BlockEntityRenderDispatcherMixin	BlockEntityRenderDispatcher	<init>,getRenderer
fabric-api-0.116.15+1.21.1.jar!fabric-renderer-indigo-0.116.15.jar	net.fabricmc.fabric.mixin.client.indigo.renderer.BlockModelRendererMixin	ModelBlockRenderer	<init>
fabric-api-0.116.15+1.21.1.jar!fabric-resource-loader-v0-0.116.15.jar	net.fabricmc.fabric.mixin.resource.loader.client.KeyedResourceReloadListenerClientMixin	BlockRenderDispatcher	<init>
immersive-winds-1.21.1-0.9.jar	net.vibzz.immersivewind.mixin.LanternBlockMixin	LanternBlock	<init>
iroh-rc-nonrt3.jar	net.vulkanmod.mixin.render.IrohBlockEntityIdsM	BlockEntityRenderDispatcher	<init>
iroh-rc-nonrt3.jar	net.vulkanmod.mixin.render.frapi.ModelBlockRendererM	ModelBlockRenderer	<init>
iroh-rc-nonrt3.jar	dev.elemore.iroh.mixin.anim.BellRendererAnimM	BellRenderer	<init>
iroh-rc-nonrt3.jar	dev.elemore.iroh.mixin.anim.ChestLidControllerAnimM	ChestLidController	getOpenness
iroh-rc-nonrt3.jar	dev.elemore.iroh.mixin.anim.ClientLevelAnimM	ClientLevel	sendBlockUpdated
iroh-rc-nonrt3.jar	dev.elemore.iroh.mixin.anim.LecternRendererAnimM	LecternRenderer	<init>
iroh-rc-nonrt3.jar	dev.elemore.iroh.mixin.anim.ShulkerBoxRendererAnimM	ShulkerBoxRenderer	<init>
iroh-rc-nonrt3.jar	dev.elemore.iroh.mixin.lod.LevelChunkMixin	LevelChunk	setBlockState
iroh-rc-nonrt3.jar!fabric-resource-loader-v0-1.3.1+5b5275af19.jar	net.fabricmc.fabric.mixin.resource.loader.client.KeyedResourceReloadListenerClientMixin	BlockRenderDispatcher	<init>
lootr-fabric-1.21.1-1.11.38.124.jar	noobanidus.mods.lootr.common.mixin.chest_blocking.MixinChestBlock	ChestBlock	<init>,isBlockedChestByBlock
modernfix-fabric-5.25.1+mc1.21.1.jar	org.embeddedt.modernfix.common.mixin.bugfix.missing_block_entities.LevelChunkMixin	LevelChunk	replaceWithPacketData
modmenu-11.0.4.jar!fabric-resource-loader-v0-1.1.3+b559734490.jar	net.fabricmc.fabric.mixin.resource.loader.client.KeyedResourceReloadListenerClientMixin	BlockRenderDispatcher	<init>
replaymod-1.21-2.6.19.jar!fabric-resource-loader-v0-1.1.4+cb5ced13d1.jar	net.fabricmc.fabric.mixin.resource.loader.client.KeyedResourceReloadListenerClientMixin	BlockRenderDispatcher	<init>
shulkerboxtooltip-fabric-5.1.9+1.21.1.jar	com.misterpemodder.shulkerboxtooltip.mixin.client.ShulkerBoxBlockMixin	ShulkerBoxBlock	<init>
supplementaries-1.21.1-4.0.1-fabric.jar	net.mehvahdjukaar.supplementaries.mixins.LanternBlockPlacementMixin	LanternBlock	<init>
voicechat-fabric-1.21.1-2.6.23.jar!fabric-resource-loader-v0-1.3.0+565991296a.jar	net.fabricmc.fabric.mixin.resource.loader.client.KeyedResourceReloadListenerClientMixin	BlockRenderDispatcher	<init>
xaerominimap-fabric-1.21.1-26.4.2.jar	xaero.common.mixin.MixinClientPlayNetworkHandler	ClientPacketListener	handleBlockUpdate,handleChunkBlocksUpdate,handleLevelChunkWithLight
xaeroworldmap-fabric-1.21.1-1.44.2.jar	xaero.map.mixin.MixinClientPlayNetworkHandler	ClientPacketListener	handleBlockUpdate,handleChunkBlocksUpdate,handleLevelChunkWithLight

```

Lines with only '(other methods)' (mixins on ClientLevel / LevelChunk / ClientPacketListener that do not touch the hooked methods) are omitted; rerun the script for the full list.
