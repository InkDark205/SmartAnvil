package inkdark.smartanvil.automation;

import inkdark.smartanvil.config.SmartAnvilConfig;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.screen.AnvilScreenHandler;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;

/**
 * Client-side, server-authoritative anvil workflow.
 *
 * The server remains authoritative for enchantment compatibility, XP cost and
 * the actual output. This controller only moves existing inventory stacks and
 * takes a result after the server has populated the output slot.
 */
public final class AnvilAutomation {
    private enum State { SEARCH, WALK, OPEN, PREPARE, WAIT_RESULT, TAKE_RESULT, PAUSE }
    private static final AnvilAutomation INSTANCE = new AnvilAutomation();

    private State state = State.SEARCH;
    private BlockPos targetAnvil;
    private int ticks;
    private int resultWaitTicks;
    private boolean pathStartedByUs;
    private boolean leftRefreshUsed;
    private int leftInventoryIndex = -1;
    private int rightInventoryIndex = -1;
    private int expectedSyncId = -1;
    private String lastNotice = "";

    private AnvilAutomation() {}
    public static AnvilAutomation get() { return INSTANCE; }

    public void tick(MinecraftClient client) {
        SmartAnvilConfig cfg = SmartAnvilConfig.get();
        if (!cfg.enabled) {
            stop(client, false);
            return;
        }
        if (client.player == null || client.world == null || client.interactionManager == null) return;
        if (++ticks < Math.max(1, cfg.actionDelayTicks)) return;
        ticks = 0;

        if (client.currentScreen != null && !(client.player.currentScreenHandler instanceof AnvilScreenHandler)) {
            pauseAndDisable(client, "Automation stopped because another screen was opened.");
            return;
        }

        switch (state) {
            case SEARCH -> findAnvil(client, cfg);
            case WALK -> walkToAnvil(client);
            case OPEN -> openAnvil(client);
            case PREPARE -> prepareInputs(client, cfg);
            case WAIT_RESULT -> waitForResult(client, cfg);
            case TAKE_RESULT -> takeResult(client, cfg);
            case PAUSE -> { }
        }
    }

    /** Toggle the master switch from the remappable Controls keybinding. */
    public void toggleEnabled(MinecraftClient client) {
        SmartAnvilConfig cfg = SmartAnvilConfig.get();
        cfg.enabled = !cfg.enabled;
        SmartAnvilConfig.save();

        if (cfg.enabled) {
            // Start from a clean state; never resume a stale inventory/path step.
            stop(client, true);
            state = State.SEARCH;
            ticks = 0;
            resultWaitTicks = 0;
            leftRefreshUsed = false;
            notify(client, "Automation enabled. Press the toggle key again to turn it off; F8 is emergency stop.");
        } else {
            stop(client, true);
            notify(client, "Automation disabled.");
        }
    }

    public void emergencyStop(MinecraftClient client) {
        SmartAnvilConfig.get().enabled = false;
        SmartAnvilConfig.save();
        stop(client, true);
        notify(client, "Emergency stop: automation and its path request cancelled.");
    }

    private void findAnvil(MinecraftClient client, SmartAnvilConfig cfg) {
        BlockPos origin = client.player.getBlockPos();
        int radius = Math.max(1, Math.min(16, cfg.anvilSearchRadius));
        targetAnvil = null;
        double bestDistance = Double.MAX_VALUE;
        for (BlockPos pos : BlockPos.iterateOutwards(origin, radius, radius, radius)) {
            double dx = pos.getX() - origin.getX();
            double dy = pos.getY() - origin.getY();
            double dz = pos.getZ() - origin.getZ();
            double distance = dx * dx + dy * dy + dz * dz;
            if (distance > (double) radius * radius || distance >= bestDistance) continue;
            BlockState blockState = client.world.getBlockState(pos);
            if (blockState.isOf(Blocks.ANVIL) || blockState.isOf(Blocks.CHIPPED_ANVIL)
                    || blockState.isOf(Blocks.DAMAGED_ANVIL)) {
                targetAnvil = pos.toImmutable();
                bestDistance = distance;
            }
        }
        if (targetAnvil == null) {
            state = State.PAUSE;
            notify(client, "No anvil found within " + radius + " blocks. Automation stopped.");
            SmartAnvilConfig.get().enabled = false;
            SmartAnvilConfig.save();
            return;
        }
        state = State.WALK;
    }

    private void walkToAnvil(MinecraftClient client) {
        if (targetAnvil == null) { state = State.SEARCH; return; }
        double distance = new Vec3d(client.player.getX(), client.player.getY(), client.player.getZ()).squaredDistanceTo(Vec3d.ofCenter(targetAnvil));
        if (distance <= 16.0) {
            cancelOwnedPath();
            state = State.OPEN;
            return;
        }
        if (!pathStartedByUs && !startBaritonePath(targetAnvil)) {
            state = State.PAUSE;
            notify(client, "Baritone API unavailable or already busy. Move within 4 blocks of the anvil, then re-enable SmartAnvil.");
            SmartAnvilConfig.get().enabled = false;
            SmartAnvilConfig.save();
        }
    }

    private void openAnvil(MinecraftClient client) {
        if (targetAnvil == null) { state = State.SEARCH; return; }
        if (new Vec3d(client.player.getX(), client.player.getY(), client.player.getZ()).squaredDistanceTo(Vec3d.ofCenter(targetAnvil)) > 25.0) {
            state = State.WALK;
            return;
        }
        BlockHitResult hit = new BlockHitResult(Vec3d.ofCenter(targetAnvil).add(0, 0.5, 0),
                Direction.UP, targetAnvil, false);
        client.interactionManager.interactBlock(client.player, Hand.MAIN_HAND, hit);
        state = State.PREPARE;
        expectedSyncId = -1;
    }

    private void prepareInputs(MinecraftClient client, SmartAnvilConfig cfg) {
        if (!(client.player.currentScreenHandler instanceof AnvilScreenHandler handler)) return;
        if (expectedSyncId == -1) expectedSyncId = handler.syncId;
        if (handler.syncId != expectedSyncId) { stop(client, true); return; }

        if (!handler.getSlot(0).hasStack() && !handler.getSlot(1).hasStack()) {
            int[] pair = choosePair(client, cfg);
            if (pair == null) {
                pauseAndDisable(client, "No safe enchantment item/book pair found. No items were moved.");
                return;
            }
            leftInventoryIndex = pair[0];
            rightInventoryIndex = pair[1];
            moveInventoryToAnvil(client, handler, leftInventoryIndex, 0);
            return;
        }
        if (handler.getSlot(0).hasStack() && !handler.getSlot(1).hasStack()) {
            if (rightInventoryIndex < 0) {
                int[] pair = choosePair(client, cfg);
                if (pair == null) {
                    pauseAndDisable(client, "No safe enchantment book found for the item in the left slot. Inputs were left untouched.");
                    return;
                }
                rightInventoryIndex = pair[1];
            }
            moveInventoryToAnvil(client, handler, rightInventoryIndex, 1);
            state = State.WAIT_RESULT;
            return;
        }
        state = State.WAIT_RESULT;
    }

    private int[] choosePair(MinecraftClient client, SmartAnvilConfig cfg) {
        var inv = client.player.getInventory();
        int bestTarget = -1, bestBook = -1;
        int bestScore = Integer.MIN_VALUE;
        // Only the 36 normal player inventory slots map to AnvilScreenHandler.
        for (int i = 0; i < Math.min(36, inv.size()); i++) {
            ItemStack target = inv.getStack(i);
            if (target.isEmpty() || target.isOf(Items.ENCHANTED_BOOK)
                    || (!target.isEnchantable() && !target.isDamageable())) continue;
            int lines = target.getEnchantments().getSize();
            if (lines >= cfg.maxEnchantmentLines && !leftRefreshUsed) continue;
            for (int j = 0; j < Math.min(36, inv.size()); j++) {
                if (i == j) continue;
                ItemStack book = inv.getStack(j);
                if (book.isEmpty() || !book.isOf(Items.ENCHANTED_BOOK)) continue;
                var stored = book.get(net.minecraft.component.DataComponentTypes.STORED_ENCHANTMENTS);
                if (stored == null || stored.isEmpty()) continue;
                int score = stored.getSize() * 100 - lines * 5 - i;
                if (cfg.mode == SmartAnvilConfig.Mode.PRIORITY) {
                    String csv = cfg.enchantmentPriorityCsv == null ? "" : cfg.enchantmentPriorityCsv;
                    // Rank every enchantment on the book by exact registry ID.
                    // The best (lowest) configured rank determines the book's priority.
                    int rank = stored.getEnchantments().stream()
                            .map(entry -> entry.getKey().map(key -> key.getValue().toString()).orElse(""))
                            .mapToInt(id -> priorityRank(csv, id))
                            .filter(value -> value >= 0)
                            .min().orElse(-1);
                    score += rank < 0 ? 0 : 10000 - rank * 100;
                }
                if (score > bestScore) { bestScore = score; bestTarget = i; bestBook = j; }
            }
        }
        if (bestTarget < 0) return null;
        return new int[]{bestTarget, bestBook};
    }

    /** Returns the zero-based exact-match rank in the configured comma-separated priority list. */
    private int priorityRank(String csv, String enchantmentId) {
        if (enchantmentId == null || enchantmentId.isBlank()) return -1;
        String[] entries = csv.split(",");
        for (int i = 0; i < entries.length; i++) {
            if (enchantmentId.equals(entries[i].trim())) return i;
        }
        return -1;
    }

    private void moveInventoryToAnvil(MinecraftClient client, AnvilScreenHandler handler, int inventoryIndex, int anvilSlot) {
        int handlerSlot = inventoryToHandlerSlot(inventoryIndex);
        if (handlerSlot < 0) {
            pauseAndDisable(client, "Unsafe inventory slot mapping; no item was moved.");
            return;
        }
        client.interactionManager.clickSlot(handler.syncId, handlerSlot, 0, SlotActionType.PICKUP, client.player);
        client.interactionManager.clickSlot(handler.syncId, anvilSlot, 0, SlotActionType.PICKUP, client.player);
    }

    private void waitForResult(MinecraftClient client, SmartAnvilConfig cfg) {
        if (!(client.player.currentScreenHandler instanceof AnvilScreenHandler handler)) return;
        if (handler.syncId != expectedSyncId) { stop(client, true); return; }
        if (!handler.getSlot(2).hasStack()) {
            // Elapsed client ticks are not combine attempts. Never refresh or
            // return either input merely because time passed.
            if (++resultWaitTicks >= 100) {
                pauseAndDisable(client, "The anvil produced no result. Inputs were left untouched; inspect the anvil before restarting.");
            }
            return;
        }
        resultWaitTicks = 0;
        state = State.TAKE_RESULT;
    }

    private void takeResult(MinecraftClient client, SmartAnvilConfig cfg) {
        if (!(client.player.currentScreenHandler instanceof AnvilScreenHandler handler)) return;
        if (!handler.getSlot(2).hasStack()) { state = State.WAIT_RESULT; return; }
        int cost = handler.getLevelCost();
        if (cfg.requireEnoughExperience && client.player.experienceLevel < cost) {
            pauseAndDisable(client, "Not enough XP: need " + cost + " levels; output was left untouched.");
            return;
        }
        int emptyInventoryIndex = findEmptyInventorySlot(client);
        if (emptyInventoryIndex < 0) {
            pauseAndDisable(client, "Inventory is full; output was not taken.");
            return;
        }
        int emptyHandlerSlot = inventoryToHandlerSlot(emptyInventoryIndex);
        if (emptyHandlerSlot < 0) {
            // Validate the destination before clicking the output.
            pauseAndDisable(client, "Unsafe output destination; output was not taken.");
            return;
        }
        client.interactionManager.clickSlot(handler.syncId, 2, 0, SlotActionType.PICKUP, client.player);
        client.interactionManager.clickSlot(handler.syncId, emptyHandlerSlot, 0,
                SlotActionType.PICKUP, client.player);
        resultWaitTicks = 0;
        leftRefreshUsed = false;
        leftInventoryIndex = -1;
        rightInventoryIndex = -1;
        state = State.PREPARE;
    }

    private int findEmptyInventorySlot(MinecraftClient client) {
        int limit = Math.min(36, client.player.getInventory().size());
        for (int i = 0; i < limit; i++) {
            if (client.player.getInventory().getStack(i).isEmpty()) return i;
        }
        return -1;
    }

    /** Maps only main inventory/hotbar indices to AnvilScreenHandler slots. */
    private int inventoryToHandlerSlot(int inventoryIndex) {
        if (inventoryIndex < 0 || inventoryIndex >= 36) return -1;
        return inventoryIndex < 9 ? 30 + inventoryIndex : 3 + inventoryIndex - 9;
    }

    private void pauseAndDisable(MinecraftClient client, String message) {
        SmartAnvilConfig.get().enabled = false;
        SmartAnvilConfig.save();
        stop(client, true);
        state = State.PAUSE;
        notify(client, message);
    }

    private boolean startBaritonePath(BlockPos pos) {
        try {
            Class<?> api = Class.forName("baritone.api.BaritoneAPI");
            Object provider = api.getMethod("getProvider").invoke(null);
            Object baritone = provider.getClass().getMethod("getPrimaryBaritone").invoke(provider);
            // Never replace a route or active custom goal owned by the user/another mod.
            Object pathing = baritone.getClass().getMethod("getPathingBehavior").invoke(baritone);
            Object isPathing = pathing.getClass().getMethod("isPathing").invoke(pathing);
            if (Boolean.TRUE.equals(isPathing)) return false;
            Object process = baritone.getClass().getMethod("getCustomGoalProcess").invoke(baritone);
            try {
                Object active = process.getClass().getMethod("isActive").invoke(process);
                if (Boolean.TRUE.equals(active)) return false;
            } catch (NoSuchMethodException ignored) {
                // If this Baritone version exposes no active-state query, pathing
                // state above is still checked before issuing our custom goal.
            }
            Class<?> goalClass = Class.forName("baritone.api.pathing.goals.GoalBlock");
            Constructor<?> constructor = goalClass.getConstructor(int.class, int.class, int.class);
            Object goal = constructor.newInstance(pos.getX(), pos.getY(), pos.getZ());
            Method setGoal = process.getClass().getMethod("setGoalAndPath",
                    Class.forName("baritone.api.pathing.goals.Goal"));
            setGoal.invoke(process, goal);
            pathStartedByUs = true;
            return true;
        } catch (ReflectiveOperationException | LinkageError ignored) {
            return false;
        }
    }

    private void cancelOwnedPath() {
        if (!pathStartedByUs) return;
        try {
            Class<?> api = Class.forName("baritone.api.BaritoneAPI");
            Object provider = api.getMethod("getProvider").invoke(null);
            Object baritone = provider.getClass().getMethod("getPrimaryBaritone").invoke(provider);
            Object process = baritone.getClass().getMethod("getCustomGoalProcess").invoke(baritone);
            process.getClass().getMethod("cancel").invoke(process);
        } catch (ReflectiveOperationException | LinkageError ignored) {
            // The optional Baritone integration must never crash the client.
        }
        pathStartedByUs = false;
    }

    private void stop(MinecraftClient client, boolean resetState) {
        cancelOwnedPath();
        if (resetState) {
            state = State.SEARCH;
            targetAnvil = null;
            expectedSyncId = -1;
            leftInventoryIndex = rightInventoryIndex = -1;
        }
    }

    private void notify(MinecraftClient client, String message) {
        if (message.equals(lastNotice)) return;
        lastNotice = message;
        if (client.player != null && SmartAnvilConfig.get().showStatusMessages)
            client.player.sendMessage(net.minecraft.text.Text.literal("[SmartAnvil] " + message), false);
    }
}
