package com.nick.worldsinglass;

import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.core.Vec3i;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.minecraft.world.phys.AABB;
import java.util.List;
import java.util.Map;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

/** Automated checks, run on a dedicated server with {@code gradlew runGameTestServer}. */
@GameTestHolder(WorldsInGlassMod.MODID)
@PrefixGameTestTemplate(false)
public final class GlobeGameTests
{
    private GlobeGameTests() {}

    /** A globe placed in creative gets its own world with its starter scene, which the block sees in miniature. */
    @GameTest(template = "empty")
    public static void globeGetsItsWorld(GameTestHelper helper)
    {
        // The test server makes a world with only the vanilla dimensions, so the globes' own is missing there; check
        // what can be checked without it (a real dedicated server has it, from the mod's data).
        boolean hasGlobeLevel = helper.getLevel().getServer().getLevel(GlobeSpace.LEVEL) != null;
        for (GlobeKind kind : GlobeKind.values())
        {
            BlockPos pos = new BlockPos(1, 1, 1);
            helper.setBlock(pos, WorldsInGlassMod.globe(kind).get().defaultBlockState());
            GlobeBlockEntity globe = (GlobeBlockEntity) helper.getBlockEntity(pos);
            int id = globe.ensureGlobe(helper.getLevel().getServer(), true);
            helper.assertTrue(id >= 0, "a " + kind.getName() + " got no world");
            if (!hasGlobeLevel)
                continue;
            helper.assertTrue(GlobeSavedData.get(helper.getLevel().getServer()).get(id) != null, "a " + kind.getName() + " has no snapshot");
            helper.assertFalse(GlobeSpace.isEmpty(helper.getLevel().getServer(), id), "a " + kind.getName() + "'s starter scene is empty");
        }
        helper.succeed();
    }

    /** A survival import builds the blocks but none of what's in them, and no entities. */
    @GameTest(template = "empty")
    public static void survivalImportBringsNoContents(GameTestHelper helper)
    {
        BlockPos from = new BlockPos(0, 1, 0), to = new BlockPos(0, 3, 0);
        helper.setBlock(from, Blocks.CHEST);
        ((ChestBlockEntity) helper.getBlockEntity(from)).setItem(0, new ItemStack(Items.DIAMOND, 64));
        helper.spawn(EntityType.ARMOR_STAND, from.east());
        StructureTemplate template = new StructureTemplate();
        template.fillFromWorld(helper.getLevel(), helper.absolutePos(from), new Vec3i(2, 1, 1), true, Blocks.STRUCTURE_VOID);

        place(helper, template, to, true);
        helper.assertBlockPresent(Blocks.CHEST, to);
        helper.assertTrue(((ChestBlockEntity) helper.getBlockEntity(to)).isEmpty(), "the chest came with its contents");
        helper.assertTrue(standsAt(helper, to.east()) == 0, "an armour stand came along");

        // Creative still copies everything, which also shows the checks above can see it.
        BlockPos creative = new BlockPos(0, 6, 0);
        place(helper, template, creative, false);
        helper.assertFalse(((ChestBlockEntity) helper.getBlockEntity(creative)).isEmpty(), "creative lost the chest's contents");
        helper.assertTrue(standsAt(helper, creative.east()) == 1, "creative lost the armour stand");
        helper.succeed();
    }

    private static void place(GameTestHelper helper, StructureTemplate template, BlockPos to, boolean survival)
    {
        BlockPos origin = helper.absolutePos(to);
        template.placeInWorld(helper.getLevel(), origin, origin,
                GlobeImport.placeSettings(origin, GlobeKind.TERRARIUM, 16, survival), helper.getLevel().random, Block.UPDATE_CLIENTS);
    }

    /** Armour stands standing in this very block (they're two blocks tall, so a box query would catch the one below). */
    private static int standsAt(GameTestHelper helper, BlockPos pos)
    {
        BlockPos at = helper.absolutePos(pos);
        return helper.getLevel().getEntitiesOfClass(ArmorStand.class, new AABB(at), stand -> stand.blockPosition().equals(at)).size();
    }

    /** Survival pays for everything a block is made of, and only with untouched items. */
    @GameTest(template = "empty")
    public static void survivalImportCost(GameTestHelper helper)
    {
        Map<Item, Integer> cost = GlobeImport.cost(List.of(
                Blocks.CANDLE.defaultBlockState().setValue(BlockStateProperties.CANDLES, 4),
                Blocks.POTTED_POPPY.defaultBlockState(),
                Blocks.RED_BED.defaultBlockState().setValue(BlockStateProperties.BED_PART, BedPart.HEAD),
                Blocks.NETHER_PORTAL.defaultBlockState()), helper.getLevel());
        helper.assertTrue(cost.equals(Map.of(Items.CANDLE, 4, Items.POPPY, 1, Items.FLOWER_POT, 1, Items.RED_BED, 1)),
                "wrong cost: " + cost);
        BlockState wheat = Blocks.WHEAT.defaultBlockState().setValue(BlockStateProperties.AGE_7, 7);
        helper.assertTrue(GlobeImport.survivalState(wheat).getValue(BlockStateProperties.AGE_7) == 0, "wheat arrived ripe");
        ItemStack full = new ItemStack(Items.SHULKER_BOX);
        full.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(List.of(new ItemStack(Items.DIAMOND))));
        helper.assertFalse(GlobeImport.plain(Items.SHULKER_BOX).test(full), "a filled shulker box would be used up");
        helper.assertTrue(GlobeImport.plain(Items.SHULKER_BOX).test(new ItemStack(Items.SHULKER_BOX)), "an empty one should pay");
        helper.succeed();
    }

    /** A player holding what's asked for can pay, and pays exactly that. */
    @GameTest(template = "empty")
    public static void survivalImportTakesPayment(GameTestHelper helper)
    {
        ServerPlayer player = net.neoforged.neoforge.common.util.FakePlayerFactory.getMinecraft(helper.getLevel());
        player.getInventory().clearContent();
        Map<Item, Integer> cost = Map.of(Items.CHEST, 1);
        helper.assertTrue(GlobeImport.missing(player, cost) != null, "an empty inventory could pay");
        player.getInventory().add(new ItemStack(Items.CHEST, 2));
        Component missing = GlobeImport.missing(player, cost);
        helper.assertTrue(missing == null, "holding chests, still missing: " + (missing == null ? "" : missing.getString()));
        GlobeImport.pay(player, cost);
        helper.assertTrue(player.getInventory().countItem(Items.CHEST) == 1, "paid " + (2 - player.getInventory().countItem(Items.CHEST)));
        helper.succeed();
    }
}
