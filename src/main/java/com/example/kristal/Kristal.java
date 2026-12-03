package com.example.kristal;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.screen.ingame.InventoryScreen;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.decoration.EndCrystalEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.Item;
import net.minecraft.item.Items;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.screen.PlayerScreenHandler;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.Identifier;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

public class Kristal implements ClientModInitializer {
    private static final int SPAWN_WAIT_TICKS = 25;
    private static final int HIT_RETRY_TICKS = 20;
    // Milisaniyelik envanter aç-al-kapat akışı
    private static final int TOTEM_PROCESS_TICKS = 2;
    // Sunucunun anchor, slot değişimi ve şarj durumunu algılaması için adım arası tick
    private static final int ANCHOR_STEP_DELAY = 6;
    // Auto Kill adımları arası bekleme
    private static final int KILL_STEP_DELAY = 4;
    private static final double AUTO_KILL_RANGE = 24.0;
    private static final double AXIS_FAR_DISTANCE = 12.0;

    private static boolean autoCrystalEnabled = true;
    private static boolean autoAnchorEnabled = true;
    private static boolean autoTotemEnabled = true;
    private static boolean autoKillEnabled = false;

    private record ServerPlaced(ServerWorld world, ServerPlayerEntity player, BlockPos pos, int hitsLeft) {
        ServerPlaced nextHit() {
            return new ServerPlaced(world, player, pos, hitsLeft - 1);
        }
    }

    private record ClientPlaced(ClientWorld world, BlockPos pos, int waitTicks, int hitsLeft) {
        ClientPlaced tickWait() {
            return new ClientPlaced(world, pos, waitTicks - 1, hitsLeft);
        }

        ClientPlaced tickHit() {
            return new ClientPlaced(world, pos, waitTicks, hitsLeft - 1);
        }
    }

    private enum AnchorStep {
        SWITCH_GLOWSTONE,
        CHARGE_ANCHOR,
        SWITCH_TOTEM,
        DETONATE_ANCHOR
    }

    private static class AnchorTask {
        final BlockPos pos;
        final Direction side;
        AnchorStep step = AnchorStep.SWITCH_GLOWSTONE;
        int waitSpawnTicks = 30;
        int stepDelayTicks = ANCHOR_STEP_DELAY;
        int chargeTries = 3;
        int detonateTries = 5;
        int timeoutTicks = 140;

        AnchorTask(BlockPos pos, Direction side) {
            this.pos = pos;
            this.side = side;
        }
    }

    private enum KillStep {
        PLACE_OBSIDIAN,
        PLACE_CRYSTAL,
        BREAK_CRYSTAL,
        THROW_PEARL,
        HIT_SWORD
    }

    private static class KillTask {
        final PlayerEntity target;
        KillStep step = KillStep.PLACE_OBSIDIAN;
        BlockPos obsidianPos;
        int delayTicks = 0;
        int crystalWaitTicks = 0;

        KillTask(PlayerEntity target) {
            this.target = target;
        }
    }

    private enum TotemStep {
        OPEN_INVENTORY,
        SWAP_AND_CLOSE
    }

    private static class TotemTask {
        TotemStep step = TotemStep.OPEN_INVENTORY;
        int ticksRemaining = TOTEM_PROCESS_TICKS;
        boolean swapped = false;
    }

    private record ModuleEntry(String name, String description, BooleanSupplier getter, Consumer<Boolean> setter) {
        boolean isEnabled() {
            return getter.getAsBoolean();
        }

        void toggle() {
            setter.accept(!isEnabled());
        }
    }

    private final List<ServerPlaced> serverQueue = new ArrayList<>();
    private final List<ClientPlaced> clientQueue = new ArrayList<>();
    private AnchorTask activeAnchorTask = null;
    private TotemTask activeTotemTask = null;
    private KillTask activeKillTask = null;

    private static final KeyBinding.Category CATEGORY =
            KeyBinding.Category.create(Identifier.of("kristal", "main"));

    private static KeyBinding MENU_KEY;

    private static boolean allowServer(MinecraftServer server) {
        return server != null;
    }

    @Override
    public void onInitializeClient() {
        MENU_KEY = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.kristal.menu", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_P, CATEGORY));

        UseBlockCallback.EVENT.register((player, world, hand, hit) -> {
            if (!player.getEntityWorld().isClient()) return ActionResult.PASS;

            BlockPos clickedPos = hit.getBlockPos();

            if (autoAnchorEnabled && world instanceof ClientWorld && player.getStackInHand(hand).isOf(Items.RESPAWN_ANCHOR)) {
                BlockPos placedPos = clickedPos.offset(hit.getSide());
                activeAnchorTask = new AnchorTask(placedPos, hit.getSide().getOpposite());
            }

            if (autoCrystalEnabled && player.getStackInHand(hand).isOf(Items.END_CRYSTAL)) {
                if (world.getBlockState(clickedPos).isOf(Blocks.OBSIDIAN) || world.getBlockState(clickedPos).isOf(Blocks.BEDROCK)) {
                    BlockPos above = clickedPos.up();
                    if (world instanceof ServerWorld sw && player instanceof ServerPlayerEntity sp && allowServer(sw.getServer())) {
                        serverQueue.add(new ServerPlaced(sw, sp, above, HIT_RETRY_TICKS));
                    } else if (world instanceof ClientWorld cw) {
                        clientQueue.add(new ClientPlaced(cw, above, SPAWN_WAIT_TICKS, HIT_RETRY_TICKS));
                    }
                }
            }

            return ActionResult.PASS;
        });

        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (!autoCrystalEnabled) {
                serverQueue.clear();
                return;
            }

            List<ServerPlaced> nextServer = new ArrayList<>();
            for (ServerPlaced p : serverQueue) {
                if (p.world().getServer() != server || !allowServer(server)) continue;

                List<EndCrystalEntity> crystals = p.world().getEntitiesByClass(
                        EndCrystalEntity.class, new Box(p.pos()).expand(0.75), e -> e.isAlive()
                );

                boolean anyAlive = false;
                for (EndCrystalEntity c : crystals) {
                    c.damage(p.world(), p.world().getDamageSources().playerAttack(p.player()), 1.0F);
                    if (!c.isRemoved()) {
                        c.kill(p.world());
                    }
                    if (!c.isRemoved() && c.isAlive()) {
                        anyAlive = true;
                    }
                }

                if (anyAlive && p.hitsLeft() > 1) {
                    nextServer.add(p.nextHit());
                }
            }
            serverQueue.clear();
            serverQueue.addAll(nextServer);
        });

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (client.options == null) return;

            while (MENU_KEY.wasPressed()) {
                if (client.currentScreen instanceof MeteorMenuScreen) {
                    client.setScreen(null);
                } else if (client.player != null) {
                    client.setScreen(new MeteorMenuScreen(List.of(
                            new ModuleEntry(
                                    "Auto Crystal",
                                    "Kristali koyunca patlayana kadar zorlar",
                                    () -> autoCrystalEnabled,
                                    v -> autoCrystalEnabled = v
                            ),
                            new ModuleEntry(
                                    "Auto Anchor",
                                    "Anchor koyunca doldurup patlatır",
                                    () -> autoAnchorEnabled,
                                    v -> autoAnchorEnabled = v
                            ),
                            new ModuleEntry(
                                    "Auto Totem",
                                    "Envanteri açıp totemi anında yan ele alır",
                                    () -> autoTotemEnabled,
                                    v -> autoTotemEnabled = v
                            ),
                            new ModuleEntry(
                                    "Auto Kill",
                                    "Y eşitlenince veya 12+ blokta pearl atıp kılıçla vurur",
                                    () -> autoKillEnabled,
                                    v -> autoKillEnabled = v
                            )
                    )));
                }
            }

            if (client.player == null || client.interactionManager == null || client.world == null) {
                clientQueue.clear();
                activeAnchorTask = null;
                activeTotemTask = null;
                activeKillTask = null;
                return;
            }

            tickAutoTotem(client);
            tickAutoAnchor(client);
            tickAutoKill(client);
            tickAutoCrystal(client);
        });
    }

    private void tickAutoKill(MinecraftClient client) {
        if (!autoKillEnabled) {
            activeKillTask = null;
            return;
        }

        if (activeKillTask != null) {
            PlayerEntity t = activeKillTask.target;
            if (!t.isAlive() || t.isRemoved() || t.getHealth() <= 0.0f
                    || client.player.distanceTo(t) > AUTO_KILL_RANGE + 4.0) {
                activeKillTask = null;
            }
        }

        if (activeKillTask == null) {
            PlayerEntity nearest = findNearestTarget(client);
            if (nearest != null) {
                activeKillTask = new KillTask(nearest);
            }
        }

        if (activeKillTask == null) return;

        if (activeKillTask.delayTicks > 0) {
            activeKillTask.delayTicks--;
            return;
        }

        PlayerInventory inv = client.player.getInventory();
        PlayerEntity target = activeKillTask.target;
        boolean shouldThrowPearl = shouldPearlToTarget(client, target);

        if (shouldThrowPearl
                && activeKillTask.step != KillStep.THROW_PEARL
                && activeKillTask.step != KillStep.HIT_SWORD) {
            activeKillTask.step = KillStep.THROW_PEARL;
        }

        switch (activeKillTask.step) {
            case PLACE_OBSIDIAN -> {
                if (shouldPearlToTarget(client, target)) {
                    activeKillTask.step = KillStep.THROW_PEARL;
                    return;
                }

                BlockPos obsPos = computeLeftObsidianPos(client, target);
                activeKillTask.obsidianPos = obsPos;

                BlockState currentState = client.world.getBlockState(obsPos);
                if (!currentState.isOf(Blocks.OBSIDIAN) && !currentState.isOf(Blocks.BEDROCK)) {
                    int obsSlot = findHotbarItem(inv, Items.OBSIDIAN);
                    if (obsSlot != -1 && currentState.isReplaceable()) {
                        inv.setSelectedSlot(obsSlot);
                        if (tryPlaceBlockAt(client, obsPos)) {
                            activeKillTask.delayTicks = KILL_STEP_DELAY;
                            activeKillTask.step = KillStep.PLACE_CRYSTAL;
                            return;
                        }
                    }
                }

                activeKillTask.delayTicks = KILL_STEP_DELAY;
                activeKillTask.step = KillStep.PLACE_CRYSTAL;
            }
            case PLACE_CRYSTAL -> {
                if (shouldPearlToTarget(client, target)) {
                    activeKillTask.step = KillStep.THROW_PEARL;
                    return;
                }

                BlockPos obsPos = activeKillTask.obsidianPos != null
                        ? activeKillTask.obsidianPos
                        : computeLeftObsidianPos(client, target);
                activeKillTask.obsidianPos = obsPos;

                BlockState baseState = client.world.getBlockState(obsPos);
                if (!baseState.isOf(Blocks.OBSIDIAN) && !baseState.isOf(Blocks.BEDROCK)) {
                    activeKillTask.step = KillStep.PLACE_OBSIDIAN;
                    activeKillTask.delayTicks = KILL_STEP_DELAY;
                    return;
                }

                BlockPos crystalSpot = obsPos.up();
                List<EndCrystalEntity> existing = client.world.getEntitiesByClass(
                        EndCrystalEntity.class, new Box(crystalSpot).expand(0.9), e -> e.isAlive()
                );

                if (existing.isEmpty()) {
                    int crystalSlot = findHotbarItem(inv, Items.END_CRYSTAL);
                    if (crystalSlot != -1 && client.world.getBlockState(crystalSpot).isAir()) {
                        inv.setSelectedSlot(crystalSlot);
                        BlockHitResult topHit = new BlockHitResult(
                                Vec3d.ofCenter(obsPos).add(0.0, 0.5, 0.0),
                                Direction.UP,
                                obsPos,
                                false
                        );
                        client.interactionManager.interactBlock(client.player, Hand.MAIN_HAND, topHit);
                        client.player.swingHand(Hand.MAIN_HAND);
                        activeKillTask.crystalWaitTicks = 10;
                    }
                }

                activeKillTask.delayTicks = KILL_STEP_DELAY;
                activeKillTask.step = KillStep.BREAK_CRYSTAL;
            }
            case BREAK_CRYSTAL -> {
                if (shouldPearlToTarget(client, target)) {
                    activeKillTask.step = KillStep.THROW_PEARL;
                    return;
                }

                BlockPos obsPos = activeKillTask.obsidianPos != null
                        ? activeKillTask.obsidianPos
                        : computeLeftObsidianPos(client, target);
                BlockPos crystalSpot = obsPos.up();

                List<EndCrystalEntity> crystals = client.world.getEntitiesByClass(
                        EndCrystalEntity.class, new Box(crystalSpot).expand(1.1), e -> e.isAlive()
                );

                if (!crystals.isEmpty()) {
                    for (EndCrystalEntity c : crystals) {
                        if (!c.isRemoved()) {
                            client.interactionManager.attackEntity(client.player, c);
                        }
                    }
                    client.player.swingHand(Hand.MAIN_HAND);
                    activeKillTask.delayTicks = KILL_STEP_DELAY;
                    activeKillTask.step = KillStep.PLACE_OBSIDIAN;
                } else if (activeKillTask.crystalWaitTicks > 0) {
                    activeKillTask.crystalWaitTicks--;
                } else {
                    activeKillTask.step = KillStep.PLACE_OBSIDIAN;
                }
            }
            case THROW_PEARL -> {
                int pearlSlot = findHotbarItem(inv, Items.ENDER_PEARL);
                if (pearlSlot != -1) {
                    inv.setSelectedSlot(pearlSlot);
                    aimAtTarget(client, target);
                    client.interactionManager.interactItem(client.player, Hand.MAIN_HAND);
                    client.player.swingHand(Hand.MAIN_HAND);
                }
                activeKillTask.delayTicks = KILL_STEP_DELAY + 2;
                activeKillTask.step = KillStep.HIT_SWORD;
            }
            case HIT_SWORD -> {
                int swordSlot = findHotbarSword(inv);
                if (swordSlot != -1) {
                    inv.setSelectedSlot(swordSlot);
                }
                if (client.player.distanceTo(target) <= 5.5) {
                    client.interactionManager.attackEntity(client.player, target);
                    client.player.swingHand(Hand.MAIN_HAND);
                }
                activeKillTask.delayTicks = KILL_STEP_DELAY;
                activeKillTask.step = shouldPearlToTarget(client, target)
                        ? KillStep.HIT_SWORD
                        : KillStep.PLACE_OBSIDIAN;
            }
        }
    }

    private static boolean shouldPearlToTarget(MinecraftClient client, PlayerEntity target) {
        if (client.player == null || target == null) return false;
        int selfY = MathHelper.floor(client.player.getY());
        int targetY = MathHelper.floor(target.getY());
        double dx = Math.abs(target.getX() - client.player.getX());
        double dz = Math.abs(target.getZ() - client.player.getZ());
        return selfY == targetY || dx >= AXIS_FAR_DISTANCE || dz >= AXIS_FAR_DISTANCE;
    }

    private static void aimAtTarget(MinecraftClient client, PlayerEntity target) {
        if (client.player == null || target == null) return;
        Vec3d eye = client.player.getEyePos();
        Vec3d aimPos = target.getBoundingBox().getCenter().add(0.0, 0.35, 0.0);
        double dx = aimPos.x - eye.x;
        double dy = aimPos.y - eye.y;
        double dz = aimPos.z - eye.z;
        double horiz = Math.hypot(dx, dz);

        float yaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        float pitch = (float) (-Math.toDegrees(Math.atan2(dy, horiz)));

        client.player.setYaw(yaw);
        client.player.setPitch(MathHelper.clamp(pitch, -89.0f, 89.0f));
    }

    private static PlayerEntity findNearestTarget(MinecraftClient client) {
        if (client.world == null || client.player == null) return null;
        return client.world.getPlayers().stream()
                .filter(p -> p != client.player)
                .filter(p -> p.isAlive() && !p.isRemoved() && p.getHealth() > 0.0f)
                .filter(p -> !p.isSpectator())
                .filter(p -> client.player.distanceTo(p) <= AUTO_KILL_RANGE)
                .min(Comparator.comparingDouble(p -> client.player.squaredDistanceTo(p)))
                .orElse(null);
    }

    private static BlockPos computeLeftObsidianPos(MinecraftClient client, PlayerEntity target) {
        double dx = target.getX() - client.player.getX();
        double dz = target.getZ() - client.player.getZ();
        double len = Math.hypot(dx, dz);

        double leftX;
        double leftZ;
        if (len > 1.0e-4) {
            double fx = dx / len;
            double fz = dz / len;
            // (0, 1, 0) x (fx, 0, fz) = (-fz, 0, fx) -> oyuncunun bakış yönüne göre sol
            leftX = -fz;
            leftZ = fx;
        } else {
            leftX = 1.0;
            leftZ = 0.0;
        }

        int y = (int) Math.floor(target.getY()) - 1;
        int x = (int) Math.floor(target.getX() + leftX * 1.35);
        int z = (int) Math.floor(target.getZ() + leftZ * 1.35);
        return new BlockPos(x, y, z);
    }

    private static boolean tryPlaceBlockAt(MinecraftClient client, BlockPos targetPos) {
        if (client.world == null || client.player == null || client.interactionManager == null) {
            return false;
        }
        for (Direction dir : Direction.values()) {
            BlockPos neighbor = targetPos.offset(dir);
            BlockState neighborState = client.world.getBlockState(neighbor);
            if (!neighborState.isAir() && !neighborState.isReplaceable()) {
                Direction placeFace = dir.getOpposite();
                Vec3d hitVec = Vec3d.ofCenter(neighbor).add(
                        placeFace.getOffsetX() * 0.5,
                        placeFace.getOffsetY() * 0.5,
                        placeFace.getOffsetZ() * 0.5
                );
                BlockHitResult hitResult = new BlockHitResult(hitVec, placeFace, neighbor, false);
                client.interactionManager.interactBlock(client.player, Hand.MAIN_HAND, hitResult);
                client.player.swingHand(Hand.MAIN_HAND);
                return true;
            }
        }
        return false;
    }

    private static int findHotbarSword(PlayerInventory inv) {
        for (int i = 0; i < 9; i++) {
            if (inv.getStack(i).isIn(ItemTags.SWORDS)) {
                return i;
            }
        }
        return -1;
    }

    private void tickAutoTotem(MinecraftClient client) {
        if (!autoTotemEnabled) {
            if (activeTotemTask != null && client.currentScreen instanceof InventoryScreen) {
                client.setScreen(null);
            }
            activeTotemTask = null;
            return;
        }

        boolean offhandHasTotem = client.player.getOffHandStack().isOf(Items.TOTEM_OF_UNDYING);
        PlayerInventory inv = client.player.getInventory();

        if (!offhandHasTotem && activeTotemTask == null && findTotemInPlayerScreen(inv) != -1) {
            activeTotemTask = new TotemTask();
        }

        if (activeTotemTask == null) return;

        if (client.currentScreen != null && !(client.currentScreen instanceof InventoryScreen)) {
            client.setScreen(null);
        }

        switch (activeTotemTask.step) {
            case OPEN_INVENTORY -> {
                if (!(client.currentScreen instanceof InventoryScreen)) {
                    client.setScreen(new InventoryScreen(client.player));
                }
                activeTotemTask.ticksRemaining = TOTEM_PROCESS_TICKS;
                activeTotemTask.step = TotemStep.SWAP_AND_CLOSE;
            }
            case SWAP_AND_CLOSE -> {
                if (!(client.currentScreen instanceof InventoryScreen)) {
                    client.setScreen(new InventoryScreen(client.player));
                }
                if (!activeTotemTask.swapped && client.player.playerScreenHandler instanceof PlayerScreenHandler handler) {
                    int handlerSlot = findTotemInPlayerScreen(inv);
                    if (handlerSlot != -1 && !client.player.getOffHandStack().isOf(Items.TOTEM_OF_UNDYING)) {
                        client.interactionManager.clickSlot(
                                handler.syncId,
                                handlerSlot,
                                40,
                                SlotActionType.SWAP,
                                client.player
                        );
                        activeTotemTask.swapped = true;
                    }
                }
                if (--activeTotemTask.ticksRemaining <= 0) {
                    if (client.currentScreen instanceof InventoryScreen) {
                        client.setScreen(null);
                    }
                    activeTotemTask = null;
                }
            }
        }
    }

    private void tickAutoAnchor(MinecraftClient client) {
        if (!autoAnchorEnabled) {
            activeAnchorTask = null;
            return;
        }

        if (activeAnchorTask == null) return;

        if (--activeAnchorTask.timeoutTicks <= 0) {
            activeAnchorTask = null;
            return;
        }

        if (!client.world.getBlockState(activeAnchorTask.pos).isOf(Blocks.RESPAWN_ANCHOR)) {
            if (--activeAnchorTask.waitSpawnTicks <= 0) {
                activeAnchorTask = null;
            }
            return;
        }

        if (activeAnchorTask.stepDelayTicks > 0) {
            activeAnchorTask.stepDelayTicks--;
            return;
        }

        PlayerInventory inv = client.player.getInventory();
        BlockHitResult hitResult = new BlockHitResult(
                Vec3d.ofCenter(activeAnchorTask.pos),
                activeAnchorTask.side,
                activeAnchorTask.pos,
                false
        );

        switch (activeAnchorTask.step) {
            case SWITCH_GLOWSTONE -> {
                int glowSlot = findHotbarItem(inv, Items.GLOWSTONE);
                if (glowSlot != -1) {
                    inv.setSelectedSlot(glowSlot);
                    activeAnchorTask.stepDelayTicks = ANCHOR_STEP_DELAY;
                    activeAnchorTask.step = AnchorStep.CHARGE_ANCHOR;
                } else {
                    activeAnchorTask.step = AnchorStep.SWITCH_TOTEM;
                }
            }
            case CHARGE_ANCHOR -> {
                int glowSlot = findHotbarItem(inv, Items.GLOWSTONE);
                if (glowSlot != -1 && !client.player.getMainHandStack().isOf(Items.GLOWSTONE)) {
                    inv.setSelectedSlot(glowSlot);
                    activeAnchorTask.stepDelayTicks = ANCHOR_STEP_DELAY;
                    return;
                }
                if (client.player.getMainHandStack().isOf(Items.GLOWSTONE)) {
                    client.interactionManager.interactBlock(client.player, Hand.MAIN_HAND, hitResult);
                    client.player.swingHand(Hand.MAIN_HAND);
                    if (--activeAnchorTask.chargeTries > 0) {
                        activeAnchorTask.stepDelayTicks = ANCHOR_STEP_DELAY;
                        return;
                    }
                }
                activeAnchorTask.stepDelayTicks = ANCHOR_STEP_DELAY;
                activeAnchorTask.step = AnchorStep.SWITCH_TOTEM;
            }
            case SWITCH_TOTEM -> {
                int totemSlot = findHotbarItem(inv, Items.TOTEM_OF_UNDYING);
                if (totemSlot != -1) {
                    inv.setSelectedSlot(totemSlot);
                }
                activeAnchorTask.stepDelayTicks = ANCHOR_STEP_DELAY;
                activeAnchorTask.step = AnchorStep.DETONATE_ANCHOR;
            }
            case DETONATE_ANCHOR -> {
                if (client.world.getBlockState(activeAnchorTask.pos).isOf(Blocks.RESPAWN_ANCHOR)) {
                    client.interactionManager.interactBlock(client.player, Hand.MAIN_HAND, hitResult);
                    client.player.swingHand(Hand.MAIN_HAND);
                    if (--activeAnchorTask.detonateTries > 0) {
                        activeAnchorTask.stepDelayTicks = ANCHOR_STEP_DELAY;
                        return;
                    }
                }
                activeAnchorTask = null;
            }
        }
    }

    private void tickAutoCrystal(MinecraftClient client) {
        if (!autoCrystalEnabled || client.isInSingleplayer()) {
            clientQueue.clear();
            return;
        }

        List<ClientPlaced> nextClient = new ArrayList<>();
        for (ClientPlaced p : clientQueue) {
            if (client.world != p.world()) continue;

            List<EndCrystalEntity> crystals = p.world().getEntitiesByClass(
                    EndCrystalEntity.class, new Box(p.pos()).expand(0.85), e -> e.isAlive()
            );

            if (!crystals.isEmpty()) {
                for (EndCrystalEntity target : crystals) {
                    if (target.isRemoved()) continue;
                    client.interactionManager.attackEntity(client.player, target);
                }
                client.player.swingHand(Hand.MAIN_HAND);

                if (p.hitsLeft() > 1) {
                    nextClient.add(p.tickHit());
                }
            } else if (p.waitTicks() > 0) {
                nextClient.add(p.tickWait());
            }
        }
        clientQueue.clear();
        clientQueue.addAll(nextClient);
    }

    private static int findHotbarItem(PlayerInventory inv, Item item) {
        for (int i = 0; i < 9; i++) {
            if (inv.getStack(i).isOf(item)) {
                return i;
            }
        }
        return -1;
    }

    private static int findTotemInPlayerScreen(PlayerInventory inv) {
        for (int i = 9; i < 36; i++) {
            if (inv.getStack(i).isOf(Items.TOTEM_OF_UNDYING)) {
                return i;
            }
        }
        for (int i = 0; i < 9; i++) {
            if (inv.getStack(i).isOf(Items.TOTEM_OF_UNDYING)) {
                return 36 + i;
            }
        }
        return -1;
    }

    private static final class MeteorMenuScreen extends Screen {
        private static final int PANEL_WIDTH = 216;
        private static final int HEADER_HEIGHT = 24;
        private static final int MODULE_HEIGHT = 32;
        private static final int START_X = 24;
        private static final int START_Y = 28;

        private final List<ModuleEntry> modules;
        private boolean wasMouseDown = false;

        private MeteorMenuScreen(List<ModuleEntry> modules) {
            super(Text.literal("Kristal Menu"));
            this.modules = modules;
        }

        @Override
        public void render(DrawContext context, int mouseX, int mouseY, float delta) {
            long windowHandle = MinecraftClient.getInstance().getWindow().getHandle();
            boolean isMouseDown = GLFW.glfwGetMouseButton(windowHandle, GLFW.GLFW_MOUSE_BUTTON_LEFT) == GLFW.GLFW_PRESS;

            if (isMouseDown && !wasMouseDown) {
                handleLeftClick(mouseX, mouseY);
            }
            wasMouseDown = isMouseDown;

            context.fill(0, 0, this.width, this.height, 0x88090B10);

            int totalHeight = HEADER_HEIGHT + (modules.size() * MODULE_HEIGHT) + 6;

            context.fill(START_X, START_Y, START_X + PANEL_WIDTH, START_Y + totalHeight, 0xE612151C);
            context.fill(START_X, START_Y, START_X + PANEL_WIDTH, START_Y + 2, 0xFF9B5DE5);
            drawBorder(context, START_X, START_Y, PANEL_WIDTH, totalHeight, 0xFF252A36);

            context.drawTextWithShadow(this.textRenderer, Text.literal("KRISTAL // MENU"), START_X + 10, START_Y + 8, 0xFFFFFF);
            context.drawTextWithShadow(this.textRenderer, Text.literal("[P]"), START_X + PANEL_WIDTH - 26, START_Y + 8, 0xFF9B5DE5);

            int currentY = START_Y + HEADER_HEIGHT;
            for (ModuleEntry mod : modules) {
                boolean hovered = mouseX >= START_X + 4 && mouseX <= START_X + PANEL_WIDTH - 4
                        && mouseY >= currentY && mouseY <= currentY + MODULE_HEIGHT - 2;
                boolean active = mod.isEnabled();

                int rowBg = active
                        ? (hovered ? 0xFF3A225A : 0xFF2B1944)
                        : (hovered ? 0xFF1E2330 : 0xFF171B24);

                context.fill(START_X + 4, currentY, START_X + PANEL_WIDTH - 4, currentY + MODULE_HEIGHT - 2, rowBg);
                if (active) {
                    context.fill(START_X + 4, currentY, START_X + 7, currentY + MODULE_HEIGHT - 2, 0xFF9B5DE5);
                }

                context.drawTextWithShadow(
                        this.textRenderer,
                        Text.literal(mod.name()),
                        START_X + 13,
                        currentY + 5,
                        active ? 0xFFD8B4FE : 0xFFE5E7EB
                );
                context.drawTextWithShadow(
                        this.textRenderer,
                        Text.literal(mod.description()),
                        START_X + 13,
                        currentY + 17,
                        0xFF9CA3AF
                );

                String status = active ? "ON" : "OFF";
                int statusColor = active ? 0xFF4ADE80 : 0xFFF87171;
                context.drawTextWithShadow(
                        this.textRenderer,
                        Text.literal(status),
                        START_X + PANEL_WIDTH - 12 - this.textRenderer.getWidth(status),
                        currentY + 11,
                        statusColor
                );

                currentY += MODULE_HEIGHT;
            }

            super.render(context, mouseX, mouseY, delta);
        }

        private void handleLeftClick(int mouseX, int mouseY) {
            int currentY = START_Y + HEADER_HEIGHT;
            for (ModuleEntry mod : modules) {
                if (mouseX >= START_X + 4 && mouseX <= START_X + PANEL_WIDTH - 4
                        && mouseY >= currentY && mouseY <= currentY + MODULE_HEIGHT - 2) {
                    mod.toggle();
                    return;
                }
                currentY += MODULE_HEIGHT;
            }
        }

        @Override
        public boolean shouldPause() {
            return false;
        }

        private static void drawBorder(DrawContext context, int x, int y, int width, int height, int color) {
            context.fill(x, y, x + width, y + 1, color);
            context.fill(x, y + height - 1, x + width, y + height, color);
            context.fill(x, y, x + 1, y + height, color);
            context.fill(x + width - 1, y, x + width, y + height, color);
        }
    }
}