package com.nick.worldsinglass;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.core.BlockPos;
import java.util.function.Predicate;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.block.state.properties.IntegerProperty;
import net.minecraft.world.level.block.MultifaceBlock;
import net.minecraft.world.level.block.FlowerPotBlock;
import net.minecraft.world.level.block.CandleCakeBlock;
import net.minecraft.world.level.block.BaseFireBlock;
import net.minecraft.world.level.block.AbstractCauldronBlock;
import net.minecraft.core.Vec3i;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.Item;
import net.minecraft.nbt.Tag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.ListTag;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructurePlaceSettings;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureProcessor;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureProcessorType;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import com.nick.worldsinglass.net.GlobeNetwork;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.stream.Stream;

/**
 * Fills a globe with a schematic: Minecraft structure files (.nbt), which is also what Create saves.
 * The globe grows to the smallest size the schematic fits in. Use {@code /globe import <file>} with a file
 * from the game's {@code schematics} folder (Create's folder), or right-click a globe holding a Create schematic.
 * {@code /globe size <16|24|32>} resizes a globe by hand, keeping what's inside.
 */
public final class GlobeImport
{
    private static final ResourceLocation CREATE_SCHEMATIC = ResourceLocation.fromNamespaceAndPath("create", "schematic");
    private static final ResourceLocation CREATE_FILE = ResourceLocation.fromNamespaceAndPath("create", "schematic_file");
    private static final ResourceLocation CREATE_OWNER = ResourceLocation.fromNamespaceAndPath("create", "schematic_owner");

    private GlobeImport() {}

    private static Path schematicsDir(MinecraftServer server)
    {
        return server.getServerDirectory().resolve("schematics").toAbsolutePath().normalize();
    }

    static void registerCommands(RegisterCommandsEvent event)
    {
        CommandDispatcher<CommandSourceStack> dispatcher = event.getDispatcher();
        // Dev game only: test from inside a globe what's normally done to it from outside.
        if (!FMLEnvironment.production)
            dispatcher.register(Commands.literal("globe")
                    .requires(source -> source.hasPermission(2))
                    .then(Commands.literal("debug")
                            .then(Commands.literal("knock").executes(context -> emulate(context, GlobeNetwork.GlobeEvent.KNOCKED)))
                            .then(Commands.literal("shake").executes(context -> emulate(context, GlobeNetwork.GlobeEvent.SHAKEN)))
                            .then(Commands.literal("showcase").executes(context -> GlobeShowcase.build(context.getSource().getPlayerOrException())))));
        dispatcher.register(Commands.literal("globe")
                .requires(source -> source.hasPermission(2))
                .then(Commands.literal("import")
                        .then(Commands.argument("file", StringArgumentType.greedyString())
                                .suggests((context, builder) -> SharedSuggestionProvider.suggest(
                                        listSchematics(context.getSource().getServer()), builder))
                                .executes(GlobeImport::runImport)))
                .then(Commands.literal("size")
                        .then(Commands.argument("size", IntegerArgumentType.integer(GlobeSpace.DEFAULT_SIZE, GlobeSpace.MAX_SIZE))
                                .suggests((context, builder) -> SharedSuggestionProvider.suggest(
                                        GlobeSpace.SIZES.stream().map(String::valueOf), builder))
                                .executes(context -> runSize(context, false))
                                .then(Commands.literal("force").executes(context -> runSize(context, true))))));
    }

    private static int emulate(CommandContext<CommandSourceStack> context, int event)
    {
        ServerPlayer player = context.getSource().getPlayer();
        if (player == null || !GlobeView.emulateFromOutside(player, event))
        {
            context.getSource().sendFailure(Component.literal("Stand inside a globe to test this."));
            return 0;
        }
        return 1;
    }

    private static List<String> listSchematics(MinecraftServer server)
    {
        Path dir = schematicsDir(server);
        if (!Files.isDirectory(dir))
            return List.of();
        try (Stream<Path> files = Files.walk(dir, 4))
        {
            return files.filter(p -> p.toString().endsWith(".nbt"))
                    .map(p -> dir.relativize(p).toString().replace('\\', '/'))
                    .sorted().toList();
        }
        catch (IOException e)
        {
            return List.of();
        }
    }

    private static int runImport(CommandContext<CommandSourceStack> context)
    {
        CommandSourceStack source = context.getSource();
        Integer id = targetGlobe(source);
        if (id == null)
            return 0;
        Path dir = schematicsDir(source.getServer());
        Path file = dir.resolve(StringArgumentType.getString(context, "file")).normalize();
        if (!file.startsWith(dir))
        {
            source.sendFailure(Component.translatable("worldsinglass.import.not_found", file.getFileName().toString()));
            return 0;
        }
        source.sendSystemMessage(importInto(source.getServer(), id, file, source.getPlayer()));
        return 1;
    }

    private static int runSize(CommandContext<CommandSourceStack> context, boolean force)
    {
        CommandSourceStack source = context.getSource();
        Integer id = targetGlobe(source);
        if (id == null)
            return 0;
        int wanted = IntegerArgumentType.getInteger(context, "size");
        int size = GlobeSpace.SIZES.stream().filter(s -> s >= wanted).findFirst().orElse(GlobeSpace.MAX_SIZE);
        // Shrinking never quietly destroys blocks: only in creative, and only when asked to.
        int lost = GlobeSpace.blocksLostByResize(source.getServer(), id, size);
        if (lost > 0 && !(force && creative(source.getPlayer())))
        {
            source.sendFailure(Component.translatable("worldsinglass.size.would_lose", size + "×" + size + "×" + size, lost));
            return 0;
        }
        GlobeSpace.resize(source.getServer(), id, size);
        source.sendSystemMessage(Component.translatable("worldsinglass.size.done", size + "×" + size + "×" + size));
        return 1;
    }

    /** The globe the player is inside, or else the globe block they're looking at. Tells them if there's neither. */
    @Nullable
    private static Integer targetGlobe(CommandSourceStack source)
    {
        ServerPlayer player = source.getPlayer();
        if (player == null)
            source.sendFailure(Component.translatable("worldsinglass.import.no_player"));
        else if (player.level().dimension() == GlobeSpace.LEVEL && GlobeSpace.idAt(player.server, player.blockPosition()) >= 0)
            return GlobeSpace.idAt(player.server, player.blockPosition());
        else if (player.pick(6, 0, false) instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK
                && player.level().getBlockEntity(hit.getBlockPos()) instanceof GlobeBlockEntity globe)
            return globe.ensureGlobe(player.server);
        else
            source.sendFailure(Component.translatable("worldsinglass.import.no_globe"));
        return null;
    }

    public static boolean isCreateSchematic(ItemStack stack)
    {
        return CREATE_SCHEMATIC.equals(BuiltInRegistries.ITEM.getKey(stack.getItem())) && component(stack, CREATE_FILE) != null;
    }

    /** Reads one of another mod's item components by name, without depending on that mod. */
    @Nullable
    private static String component(ItemStack stack, ResourceLocation name)
    {
        DataComponentType<?> type = BuiltInRegistries.DATA_COMPONENT_TYPE.get(name);
        Object value = type == null ? null : stack.get(type);
        return value == null ? null : value.toString();
    }

    /** A player asked to import the schematic in their hand into the globe at {@code pos}: check it's real and in reach. */
    public static void importHeldAt(ServerPlayer player, BlockPos pos)
    {
        if (!player.level().isLoaded(pos) || player.distanceToSqr(pos.getCenter()) > 8 * 8
                || !(player.level().getBlockEntity(pos) instanceof GlobeBlockEntity globe))
            return;
        for (InteractionHand hand : InteractionHand.values())
        {
            ItemStack stack = player.getItemInHand(hand);
            if (isCreateSchematic(stack))
            {
                player.swing(hand, true);
                importHeldSchematic(player, stack, globe);
                return;
            }
        }
    }

    /** Last tick each player imported with a schematic: one click can arrive by more than one route. */
    private static final Map<java.util.UUID, Integer> lastHeldImport = new java.util.HashMap<>();

    /** Right-clicking a globe with a Create schematic in hand: import that schematic. */
    static void importHeldSchematic(ServerPlayer player, ItemStack stack, GlobeBlockEntity globe)
    {
        int now = player.server.getTickCount();
        Integer last = lastHeldImport.put(player.getUUID(), now);
        if (last != null && now - last < 10)
            return;
        // Create keeps schematics uploaded at a schematic table per player; local ones sit in the folder itself.
        Path dir = schematicsDir(player.server);
        String name = component(stack, CREATE_FILE);
        String owner = component(stack, CREATE_OWNER);
        if (name == null)
            return;
        Path file = dir.resolve("uploaded").resolve(owner == null ? "" : owner).resolve(name).normalize();
        if (!Files.exists(file))
            file = dir.resolve(name).normalize();
        if (!file.startsWith(dir))
            return;
        player.sendSystemMessage(importInto(player.server, globe.ensureGlobe(player.server), file, player));
    }

    /** Creative players (and the server itself) build for free; everyone else pays for every block. */
    private static boolean creative(@Nullable ServerPlayer player)
    {
        return player == null || player.getAbilities().instabuild;
    }

    /**
     * Fills a globe with the schematic in {@code file}, centred, growing the globe if it needs to.
     * In creative it replaces whatever is there. In survival the globe must be empty (nothing is thrown away),
     * and {@code player} pays for every block from their inventory (nothing comes from nowhere): containers arrive
     * empty, mobs and other entities stay behind, and see {@link #survivalState} for the rest.
     * Returns a message for the player.
     */
    public static Component importInto(MinecraftServer server, int id, Path file, @Nullable ServerPlayer player)
    {
        ServerLevel level = server.getLevel(GlobeSpace.LEVEL);
        String fileName = file.getFileName().toString();
        if (level == null)
            return Component.translatable("worldsinglass.import.failed", fileName, "no globe dimension");
        if (!Files.isRegularFile(file))
            return Component.translatable("worldsinglass.import.not_found", fileName);

        StructureTemplate template;
        try
        {
            CompoundTag tag = NbtIo.readCompressed(file, NbtAccounter.unlimitedHeap());
            template = server.getStructureManager().readStructure(tag);
        }
        catch (IOException | RuntimeException e)
        {
            return Component.translatable("worldsinglass.import.failed", fileName, String.valueOf(e.getMessage()));
        }

        GlobeSavedData data = GlobeSavedData.get(server);
        GlobeKind kind = data.kindOf(id);
        Vec3i dims = template.getSize();
        String dimsText = dims.getX() + "×" + dims.getY() + "×" + dims.getZ();
        Integer size = GlobeSpace.SIZES.stream().filter(s -> kind.fits(dims.getX(), dims.getY(), dims.getZ(), s)).findFirst().orElse(null);
        if (size == null)
            return Component.translatable("worldsinglass.import.too_big", fileName, dimsText, GlobeSpace.MAX_SIZE + "×" + GlobeSpace.MAX_SIZE + "×" + GlobeSpace.MAX_SIZE);

        boolean survival = !creative(player);
        if (!survival)
            GlobeSpace.clearSpace(level, GlobeSpace.interiorMin(server, id), kind, data.sizeOf(id), true);
        else
        {
            if (!GlobeSpace.isEmpty(server, id))
                return Component.translatable("worldsinglass.import.not_empty");
            CompoundTag saved = template.save(new CompoundTag());
            // With several palettes the game picks one at random, so what's paid for needn't be what gets built.
            if (saved.contains("palettes"))
                return Component.translatable("worldsinglass.import.palettes", fileName);
            Map<Item, Integer> cost = cost(saved, level);
            Component missing = missing(player, cost);
            if (missing != null)
                return Component.translatable("worldsinglass.import.missing", fileName, missing);
            pay(player, cost);
        }
        GlobeSpace.resize(server, id, size);
        // Only now: growing may have moved the globe to a roomier slot.
        BlockPos min = GlobeSpace.interiorMin(server, id);

        // Centre it; a terrarium stands it on the floor, round globes and bottles float it in the middle.
        int y = kind.space.hasFloor() ? 0 : (size - dims.getY()) / 2;
        BlockPos origin = min.offset((size - dims.getX()) / 2, y, (size - dims.getZ()) / 2);
        StructurePlaceSettings settings = placeSettings(min, kind, size, survival);
        template.placeInWorld(level, origin, origin, settings, level.random, Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);

        GlobeSpace.refreshSnapshot(server, id);
        if (player != null)
            GlobeAdvancements.award(player, "ship_shape");
        return Component.translatable("worldsinglass.import.done", fileName, dimsText, size + "×" + size + "×" + size);
    }

    // ---- What a schematic costs in survival ----

    /** How a schematic is put down: only inside the glass, and in survival only what was paid for. */
    static StructurePlaceSettings placeSettings(BlockPos min, GlobeKind kind, int size, boolean survival)
    {
        return new StructurePlaceSettings().setIgnoreEntities(survival).addProcessor(new InsideOnly(min, kind, size, survival));
    }

    /** The items needed to build a saved structure: what you'd use placing it by hand. */
    private static Map<Item, Integer> cost(CompoundTag saved, ServerLevel level)
    {
        ListTag paletteTag = saved.getList("palette", Tag.TAG_COMPOUND);
        List<BlockState> palette = new ArrayList<>();
        for (int i = 0; i < paletteTag.size(); i++)
            palette.add(NbtUtils.readBlockState(BuiltInRegistries.BLOCK.asLookup(), paletteTag.getCompound(i)));
        List<BlockState> states = new ArrayList<>();
        ListTag blocks = saved.getList("blocks", Tag.TAG_COMPOUND);
        for (int i = 0; i < blocks.size(); i++)
        {
            int index = blocks.getCompound(i).getInt("state");
            if (index >= 0 && index < palette.size())
                states.add(palette.get(index));
        }
        return cost(states, level);
    }

    static Map<Item, Integer> cost(List<BlockState> states, ServerLevel level)
    {
        Map<Item, Integer> cost = new LinkedHashMap<>();
        // Doors, beds and tall flowers are one item for two halves. Count the halves apart and charge for the
        // larger number, so a lone half (which could drop the whole item) isn't free.
        Map<Item, int[]> halves = new LinkedHashMap<>();
        for (BlockState original : states)
        {
            BlockState state = survivalState(original);
            if (state == null || state.isAir())
                continue;
            Block block = state.getBlock();
            if (block == Blocks.WATER)
                continue; // water is free, as in vanilla: two sources make endless more
            if (block == Blocks.LAVA)
            {
                if (state.getFluidState().isSource())
                    cost.merge(Items.LAVA_BUCKET, 1, Integer::sum);
                continue;
            }
            Item item = itemFor(state, level);
            if (item == Items.AIR)
                continue;
            // The clone item of a potted plant is only the plant.
            if (block instanceof FlowerPotBlock pot && pot.getPotted() != Blocks.AIR)
                cost.merge(Items.FLOWER_POT, 1, Integer::sum);
            if (state.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF))
                halves.computeIfAbsent(item, i -> new int[2])[state.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF).ordinal()]++;
            else if (state.hasProperty(BlockStateProperties.BED_PART))
                halves.computeIfAbsent(item, i -> new int[2])[state.getValue(BlockStateProperties.BED_PART).ordinal()]++;
            else
                cost.merge(item, count(state), Integer::sum);
        }
        halves.forEach((item, n) -> cost.merge(item, Math.max(n[0], n[1]), Integer::sum));
        return cost;
    }

    /** The item you'd pick for this block (a wall torch is a torch), or air if there's none. */
    private static Item itemFor(BlockState state, ServerLevel level)
    {
        Block block = state.getBlock();
        Item item;
        try
        {
            item = block.getCloneItemStack(level, BlockPos.ZERO, state).getItem();
        }
        catch (RuntimeException e)
        {
            item = block.asItem();
        }
        return item == Items.AIR ? block.asItem() : item;
    }

    /** How many items one block of this state is made of. */
    private static int count(BlockState state)
    {
        if (state.hasProperty(BlockStateProperties.SLAB_TYPE))
            return state.getValue(BlockStateProperties.SLAB_TYPE) == SlabType.DOUBLE ? 2 : 1;
        for (IntegerProperty property : List.of(BlockStateProperties.CANDLES, BlockStateProperties.PICKLES,
                BlockStateProperties.EGGS, BlockStateProperties.FLOWER_AMOUNT, BlockStateProperties.LAYERS))
            if (state.hasProperty(property))
                return state.getValue(property);
        // Glow lichen and sculk veins give one back for every side they cover.
        if (state.getBlock() instanceof MultifaceBlock)
            return Math.max(1, MultifaceBlock.availableFaces(state).size());
        return 1;
    }

    /**
     * What a schematic's block becomes in survival, or null to leave it out. Anything a block's state holds that
     * could be harvested (ripe crops, honey, compost, cauldron contents, anchor charges, eyes of ender) starts
     * empty, and blocks with no item to pay with (portals, fire) aren't built at all.
     */
    @Nullable
    static BlockState survivalState(BlockState state)
    {
        Block block = state.getBlock();
        if (state.isAir() || block == Blocks.STRUCTURE_VOID || block == Blocks.WATER || block == Blocks.LAVA)
            return state;
        if (block instanceof AbstractCauldronBlock)
            return Blocks.CAULDRON.defaultBlockState();
        if (block instanceof CandleCakeBlock)
            return Blocks.CAKE.defaultBlockState();
        if (block.asItem() == Items.AIR && (block == Blocks.NETHER_PORTAL || block == Blocks.END_PORTAL
                || block == Blocks.END_GATEWAY || block instanceof BaseFireBlock))
            return null;
        for (Property<?> property : state.getProperties())
            if (property.getName().equals("age") || property == BlockStateProperties.LEVEL_COMPOSTER
                    || property == BlockStateProperties.LEVEL_HONEY || property == BlockStateProperties.RESPAWN_ANCHOR_CHARGES
                    || property == BlockStateProperties.EYE || property == BlockStateProperties.BERRIES)
                state = reset(state, property);
        return state;
    }

    private static <T extends Comparable<T>> BlockState reset(BlockState state, Property<T> property)
    {
        return state.setValue(property, state.getBlock().defaultBlockState().getValue(property));
    }

    /** What the player is short of, as a short list, or null if they have it all. */
    @Nullable
    static Component missing(ServerPlayer player, Map<Item, Integer> cost)
    {
        List<String> parts = new ArrayList<>();
        int more = 0;
        for (Map.Entry<Item, Integer> entry : cost.entrySet())
        {
            // A count of 0 only counts.
            int short_ = entry.getValue() - player.getInventory().clearOrCountMatchingItems(
                    plain(entry.getKey()), 0, player.inventoryMenu.getCraftSlots());
            if (short_ <= 0)
                continue;
            if (parts.size() < 6)
                parts.add(short_ + "× " + entry.getKey().getDescription().getString());
            else
                more++;
        }
        if (parts.isEmpty())
            return null;
        String text = String.join(", ", parts) + (more > 0 ? " and " + more + " more" : "");
        return Component.literal(text);
    }

    /** Only untouched items pay: never a filled shulker box, or anything else carrying something of its own. */
    static Predicate<ItemStack> plain(Item item)
    {
        ItemStack fresh = new ItemStack(item);
        return stack -> ItemStack.isSameItemSameComponents(stack, fresh);
    }

    static void pay(ServerPlayer player, Map<Item, Integer> cost)
    {
        cost.forEach((item, count) ->
                player.getInventory().clearOrCountMatchingItems(plain(item), count, player.inventoryMenu.getCraftSlots()));
        // Lava buckets are emptied into the globe; you keep the buckets.
        Integer buckets = cost.get(Items.LAVA_BUCKET);
        if (buckets != null)
            player.getInventory().placeItemBackInInventory(new ItemStack(Items.BUCKET, buckets));
    }

    /** Leaves out any block that would land outside the build space (e.g. in a round globe's corners, on its walls). */
    private static final class InsideOnly extends StructureProcessor
    {
        private final BlockPos min;
        private final GlobeKind kind;
        private final int size;

        private final boolean survival;

        InsideOnly(BlockPos min, GlobeKind kind, int size, boolean survival)
        {
            this.survival = survival;
            this.min = min;
            this.kind = kind;
            this.size = size;
        }

        @Nullable
        @Override
        public StructureTemplate.StructureBlockInfo processBlock(LevelReader level, BlockPos offset, BlockPos pos,
                                                                 StructureTemplate.StructureBlockInfo original,
                                                                 StructureTemplate.StructureBlockInfo placed, StructurePlaceSettings settings)
        {
            BlockPos p = placed.pos().subtract(min);
            if (!kind.inside(p.getX(), p.getY(), p.getZ(), size))
                return null;
            if (!survival)
                return placed;
            // No block data: that's where chest contents, loot tables, spawner mobs and sign commands live.
            BlockState state = survivalState(placed.state());
            return state == null ? null : new StructureTemplate.StructureBlockInfo(placed.pos(), state, null);
        }

        @Override
        protected StructureProcessorType<?> getType()
        {
            return StructureProcessorType.NOP;
        }
    }
}
