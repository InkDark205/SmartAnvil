package inkdark.smartanvil.automation;

import inkdark.smartanvil.config.SmartAnvilConfig;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.ingame.InventoryScreen;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.item.ItemStack;
import net.minecraft.enchantment.Enchantment;
import net.minecraft.enchantment.EnchantmentHelper;
import net.minecraft.registry.entry.RegistryEntry;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.item.Items;
import net.minecraft.screen.AnvilScreenHandler;
import net.minecraft.screen.PlayerScreenHandler;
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
 * Equipped armor is only moved through the normal player inventory handler,
 * and is restored to its equipment slot after a successful combine.
 */
public final class AnvilAutomation {
    private enum State {
        SEARCH, WALK, OPEN, PREPARE, WAIT_RESULT, TAKE_RESULT,
        ARMOR_TO_INVENTORY, OPEN_INVENTORY_TO_RESTORE, RESTORE_ARMOR,
        DROP_MAXED_BOOK, VERIFY_MAXED_BOOK_DROP, PAUSE
    }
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
    private int equippedArmorSlot = -1;
    private int armorInventoryIndex = -1;
    private int resultInventoryIndex = -1;
    private int pendingDropInventoryIndex = -1;
    private boolean pendingBookMerge;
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

        boolean inventoryTransferState = state == State.ARMOR_TO_INVENTORY || state == State.RESTORE_ARMOR;
        if (client.currentScreen != null
                && !(client.player.currentScreenHandler instanceof AnvilScreenHandler)
                && !(inventoryTransferState && client.currentScreen instanceof InventoryScreen)) {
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
            case ARMOR_TO_INVENTORY -> moveEquippedArmorToInventory(client);
            case OPEN_INVENTORY_TO_RESTORE -> openInventoryToRestore(client);
            case RESTORE_ARMOR -> restoreEquippedArmor(client);
            case DROP_MAXED_BOOK -> dropMaxedBook(client);
            case VERIFY_MAXED_BOOK_DROP -> verifyMaxedBookDrop(client);
            case PAUSE -> { }
        }
    }

    /** Toggle the master switch from the remappable Controls keybinding. */
    public void toggleEnabled(MinecraftClient client) {
        SmartAnvilConfig cfg = SmartAnvilConfig.get();
        cfg.enabled = !cfg.enabled;
        SmartAnvilConfig.save();

        if (cfg.enabled) {
            stop(client, true);
            state = State.SEARCH;
            ticks = 0;
            resultWaitTicks = 0;
            leftRefreshUsed = false;
            equippedArmorSlot = armorInventoryIndex = resultInventoryIndex = -1;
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
            // First consolidate enchanted books with other books. The merged book
            // remains in inventory until it reaches the configured line threshold.
            if (cfg.autoRemoveMaxedBooks) {
                int maxedIndex = findMaxedBookInventoryIndex(client, cfg);
                if (maxedIndex >= 0) {
                    pendingDropInventoryIndex = maxedIndex;
                    state = State.DROP_MAXED_BOOK;
                    return;
                }
            }
            int[] bookPair = chooseBookPair(client, cfg);
            if (bookPair != null) {
                pendingBookMerge = true;
                leftInventoryIndex = bookPair[0];
                rightInventoryIndex = bookPair[1];
                moveInventoryToAnvil(client, handler, leftInventoryIndex, 0);
                return;
            }

            int[] pair = choosePair(client, cfg);
            if (pair == null) {
                int armorSlot = findEligibleEquippedArmorSlot(client, cfg);
                if (armorSlot >= 0 && findEmptyInventorySlot(client) >= 0) {
                    equippedArmorSlot = armorSlot;
                    beginArmorTransfer(client);
                    return;
                }
                pauseAndDisable(client, armorSlot >= 0
                        ? "Equipped armor can be used, but no empty inventory slot is available to remove it safely."
                        : "No safe item/book pair found in inventory or removable equipped armor. No items were moved.");
                return;
            }
            pendingBookMerge = false;
            leftInventoryIndex = pair[0];
            rightInventoryIndex = pair[1];
            moveInventoryToAnvil(client, handler, leftInventoryIndex, 0);
            return;
        }
        if (handler.getSlot(0).hasStack() && !handler.getSlot(1).hasStack()) {
            if (rightInventoryIndex < 0) {
                if (pendingBookMerge) {
                    pauseAndDisable(client, "Book merge lost its second input reference; left book was left untouched.");
                    return;
                }
                int[] pair = choosePair(client, cfg);
                if (pair == null) {
                    pauseAndDisable(client, "No safe enchantment book found for the item in the left slot. Inputs were left untouched.");
                    return;
                }
                rightInventoryIndex = pair[1];
            }
            ItemStack rightInput = client.player.getInventory().getStack(rightInventoryIndex);
            if (pendingBookMerge && (rightInput.isEmpty() || !rightInput.isOf(Items.ENCHANTED_BOOK))) {
                pauseAndDisable(client, "Second book is no longer in its expected inventory slot. Left book was left untouched.");
                return;
            }
            moveInventoryToAnvil(client, handler, rightInventoryIndex, 1);
            state = State.WAIT_RESULT;
            return;
        }
        state = State.WAIT_RESULT;
    }

    /**
     * Selects two enchanted books that can contribute at least one enchantment
     * improvement when combined. The right-hand/source book obeys the clutter
     * limit; a growing left-hand book may exceed that limit up to the completion
     * threshold so it can be consolidated over multiple anvil operations.
     */
    private int[] chooseBookPair(MinecraftClient client, SmartAnvilConfig cfg) {
        var inventory = client.player.getInventory();
        int bestLeft = -1, bestRight = -1, bestScore = Integer.MIN_VALUE;
        for (int left = 0; left < Math.min(36, inventory.size()); left++) {
            ItemStack leftBook = inventory.getStack(left);
            var leftData = leftBook.get(net.minecraft.component.DataComponentTypes.STORED_ENCHANTMENTS);
            if (leftBook.isEmpty() || !leftBook.isOf(Items.ENCHANTED_BOOK)
                    || leftData == null || leftData.isEmpty()
                    || leftData.getSize() >= cfg.maxEnchantmentLines) continue;

            for (int right = 0; right < Math.min(36, inventory.size()); right++) {
                if (left == right) continue;
                ItemStack rightBook = inventory.getStack(right);
                var rightData = rightBook.get(net.minecraft.component.DataComponentTypes.STORED_ENCHANTMENTS);
                if (rightBook.isEmpty() || !rightBook.isOf(Items.ENCHANTED_BOOK)
                        || rightData == null || rightData.isEmpty()
                        || rightData.getSize() > cfg.maxBookEnchantments) continue;
                if (!hasUsefulBookMerge(leftData, rightData)) continue;

                int estimatedLines = estimateMergedBookLines(leftData, rightData);
                int score = estimatedLines * 100 + leftData.getSize() * 10 + rightData.getSize();
                if (score > bestScore) {
                    bestScore = score;
                    bestLeft = left;
                    bestRight = right;
                }
            }
        }
        return bestLeft < 0 ? null : new int[]{bestLeft, bestRight};
    }

    private boolean hasUsefulBookMerge(
            net.minecraft.component.type.ItemEnchantmentsComponent left,
            net.minecraft.component.type.ItemEnchantmentsComponent right) {
        List<RegistryEntry<Enchantment>> existing = new ArrayList<>(left.getEnchantments());
        for (RegistryEntry<Enchantment> enchantment : right.getEnchantments()) {
            String enchantmentId = enchantment.getKey()
                    .map(key -> key.getValue().toString()).orElse("");
            if (enchantmentId.isBlank()) continue;
            int leftLevel = left.getLevel(enchantment);
            int rightLevel = right.getLevel(enchantment);
            if (leftLevel > 0) {
                int resultingLevel = leftLevel == rightLevel
                        ? Math.min(leftLevel + 1, enchantment.value().getMaxLevel())
                        : Math.max(leftLevel, rightLevel);
                if (resultingLevel > leftLevel) return true;
            } else if (EnchantmentHelper.isCompatible(existing, enchantment)) {
                return true;
            }
        }
        return false;
    }

    private int estimateMergedBookLines(
            net.minecraft.component.type.ItemEnchantmentsComponent left,
            net.minecraft.component.type.ItemEnchantmentsComponent right) {
        int count = left.getSize();
        List<RegistryEntry<Enchantment>> existing = new ArrayList<>(left.getEnchantments());
        for (RegistryEntry<Enchantment> enchantment : right.getEnchantments()) {
            String enchantmentId = enchantment.getKey()
                    .map(key -> key.getValue().toString()).orElse("");
            if (enchantmentId.isBlank() || left.getLevel(enchantment) > 0) continue;
            if (EnchantmentHelper.isCompatible(existing, enchantment)) {
                existing.add(enchantment);
                count++;
            }
        }
        return count;
    }

    private int findMaxedBookInventoryIndex(MinecraftClient client, SmartAnvilConfig cfg) {
        var inventory = client.player.getInventory();
        for (int i = 0; i < Math.min(36, inventory.size()); i++) {
            ItemStack stack = inventory.getStack(i);
            if (!stack.isOf(Items.ENCHANTED_BOOK)) continue;
            var stored = stack.get(net.minecraft.component.DataComponentTypes.STORED_ENCHANTMENTS);
            if (stored != null && stored.getSize() >= cfg.maxEnchantmentLines) return i;
        }
        return -1;
    }

    /** Drops only the explicitly configured max-line enchanted book, never any other stack. */
    private void dropMaxedBook(MinecraftClient client) {
        if (!(client.player.currentScreenHandler instanceof AnvilScreenHandler handler)
                || pendingDropInventoryIndex < 0 || pendingDropInventoryIndex >= 36) {
            pauseAndDisable(client, "Cannot safely drop maxed book: anvil inventory handler or target slot is unavailable.");
            return;
        }
        ItemStack stack = client.player.getInventory().getStack(pendingDropInventoryIndex);
        var stored = stack.get(net.minecraft.component.DataComponentTypes.STORED_ENCHANTMENTS);
        if (!stack.isOf(Items.ENCHANTED_BOOK) || stored == null
                || stored.getSize() < SmartAnvilConfig.get().maxEnchantmentLines) {
            pauseAndDisable(client, "Maxed-book drop cancelled because the target slot no longer contains a qualifying book.");
            return;
        }
        int handlerSlot = inventoryToHandlerSlot(pendingDropInventoryIndex);
        if (handlerSlot < 0 || !handler.getSlot(handlerSlot).getStack().isOf(Items.ENCHANTED_BOOK)) {
            pauseAndDisable(client, "Maxed-book drop cancelled because the inventory slot mapping could not be verified.");
            return;
        }
        client.interactionManager.clickSlot(handler.syncId, handlerSlot, 1, SlotActionType.THROW, client.player);
        state = State.VERIFY_MAXED_BOOK_DROP;
    }

    private void verifyMaxedBookDrop(MinecraftClient client) {
        if (pendingDropInventoryIndex < 0 || pendingDropInventoryIndex >= 36) {
            pauseAndDisable(client, "Maxed-book drop could not be verified; automation stopped.");
            return;
        }
        if (!client.player.getInventory().getStack(pendingDropInventoryIndex).isEmpty()) {
            pauseAndDisable(client, "Server did not confirm maxed-book drop. Remaining item was left in inventory.");
            return;
        }
        pendingDropInventoryIndex = -1;
        pendingBookMerge = false;
        notify(client, "Book reached " + SmartAnvilConfig.get().maxEnchantmentLines
                + " enchantment lines and was dropped as configured.");
        state = State.PREPARE;
    }

    private int[] choosePair(MinecraftClient client, SmartAnvilConfig cfg) {
        var inv = client.player.getInventory();
        int bestTarget = -1, bestBook = -1;
        int bestScore = Integer.MIN_VALUE;
        for (int i = 0; i < Math.min(36, inv.size()); i++) {
            ItemStack target = inv.getStack(i);
            if (!isEligibleTarget(target, cfg)) continue;
            int lines = target.getEnchantments().getSize();
            for (int j = 0; j < Math.min(36, inv.size()); j++) {
                if (i == j) continue;
                ItemStack book = inv.getStack(j);
                if (book.isEmpty() || !book.isOf(Items.ENCHANTED_BOOK)) continue;
                var stored = book.get(net.minecraft.component.DataComponentTypes.STORED_ENCHANTMENTS);
                if (stored == null || stored.isEmpty()) continue;

                // Reject cluttered books before considering them as an anvil input.
                // This only excludes them from selection; it never deletes or moves them.
                if (stored.getSize() > cfg.maxBookEnchantments) continue;

                List<RegistryEntry<Enchantment>> applicable = getApplicableEnchantments(target, stored.getEnchantments());
                // A book is useful only if at least one identified enchantment can apply.
                if (applicable.isEmpty()) continue;

                String ids = applicable.stream()
                        .map(entry -> entry.getKey().map(key -> key.getValue().toString()).orElse(""))
                        .filter(id -> !id.isBlank())
                        .reduce((left, right) -> left + "," + right)
                        .orElse("");
                int score = applicable.size() * 100 - lines * 5 - i;
                if (cfg.mode == SmartAnvilConfig.Mode.PRIORITY) {
                    String csv = cfg.enchantmentPriorityCsv == null ? "" : cfg.enchantmentPriorityCsv;
                    int rank = applicable.stream()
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

    /**
     * Returns only enchantments whose registry ID can be read, whose item predicate
     * accepts the target, and which do not conflict with enchantments already on it.
     * Shared by inventory and equipped-armor candidate selection.
     */
    private List<RegistryEntry<Enchantment>> getApplicableEnchantments(
            ItemStack target, java.util.Set<RegistryEntry<Enchantment>> storedEnchantments) {
        List<RegistryEntry<Enchantment>> applicable = new ArrayList<>();
        List<RegistryEntry<Enchantment>> existing =
                new ArrayList<>(target.getEnchantments().getEnchantments());
        for (RegistryEntry<Enchantment> enchantment : storedEnchantments) {
            String id = enchantment.getKey().map(key -> key.getValue().toString()).orElse("");
            if (id.isBlank()) continue;
            if (!enchantment.value().isAcceptableItem(target)) continue;
            if (!EnchantmentHelper.isCompatible(existing, enchantment)) continue;
            applicable.add(enchantment);
        }
        return applicable;
    }

    private boolean isEligibleTarget(ItemStack stack, SmartAnvilConfig cfg) {
        if (stack.isEmpty() || stack.isOf(Items.ENCHANTED_BOOK)
                || (!stack.isEnchantable() && !stack.isDamageable())) return false;
        int lines = stack.getEnchantments().getSize();
        return lines < cfg.maxEnchantmentLines || leftRefreshUsed;
    }

    private int findEligibleEquippedArmorSlot(MinecraftClient client, SmartAnvilConfig cfg) {
        PlayerScreenHandler playerHandler = client.player.playerScreenHandler;
        for (int slotId = 5; slotId <= 8; slotId++) {
            var slot = playerHandler.getSlot(slotId);
            ItemStack armor = slot.getStack();
            if (!isEligibleTarget(armor, cfg) || !slot.canTakeItems(client.player)) continue;
            boolean hasCompatibleBook = false;
            for (int i = 0; i < Math.min(36, client.player.getInventory().size()); i++) {
                ItemStack book = client.player.getInventory().getStack(i);
                if (!book.isOf(Items.ENCHANTED_BOOK)) continue;
                var stored = book.get(net.minecraft.component.DataComponentTypes.STORED_ENCHANTMENTS);
                if (stored == null || stored.isEmpty() || stored.getSize() > cfg.maxBookEnchantments) continue;
                if (!getApplicableEnchantments(armor, stored.getEnchantments()).isEmpty()) {
                    hasCompatibleBook = true;
                    break;
                }
            }
            if (hasCompatibleBook) return slotId;
        }
        return -1;
    }

    /** Closes the anvil and opens the ordinary inventory so the server validates armor removal. */
    private void beginArmorTransfer(MinecraftClient client) {
        client.player.closeHandledScreen();
        client.setScreen(new InventoryScreen(client.player));
        state = State.ARMOR_TO_INVENTORY;
        ticks = 0;
    }

    private void moveEquippedArmorToInventory(MinecraftClient client) {
        if (!(client.player.currentScreenHandler instanceof PlayerScreenHandler handler)
                || !(client.currentScreen instanceof InventoryScreen)) return;
        if (equippedArmorSlot < 5 || equippedArmorSlot > 8) {
            pauseAndDisable(client, "Invalid equipped armor slot; no item was moved.");
            return;
        }
        var armorSlot = handler.getSlot(equippedArmorSlot);
        if (!armorSlot.hasStack() || !armorSlot.canTakeItems(client.player)) {
            pauseAndDisable(client, "Equipped armor cannot be removed safely (possibly binding curse). No item was moved.");
            return;
        }
        int emptyIndex = findEmptyInventorySlot(client);
        int destinationSlot = playerScreenSlotForInventory(emptyIndex);
        if (destinationSlot < 0 || !handler.getSlot(destinationSlot).getStack().isEmpty()) {
            pauseAndDisable(client, "No verified empty inventory destination for equipped armor. No item was moved.");
            return;
        }
        client.interactionManager.clickSlot(handler.syncId, equippedArmorSlot, 0, SlotActionType.PICKUP, client.player);
        client.interactionManager.clickSlot(handler.syncId, destinationSlot, 0, SlotActionType.PICKUP, client.player);
        if (!handler.getCursorStack().isEmpty()) {
            // Try to put the cursor stack back into its original equipment slot.
            client.interactionManager.clickSlot(handler.syncId, equippedArmorSlot, 0, SlotActionType.PICKUP, client.player);
            if (!handler.getCursorStack().isEmpty()) {
                pauseAndDisable(client, "Armor transfer was rejected; cursor still holds an item. Inventory screen left open for manual recovery.");
                return;
            }
            pauseAndDisable(client, "Armor transfer was rejected by the server. Original equipment slot restored.");
            return;
        }
        if (!handler.getSlot(destinationSlot).hasStack()) {
            pauseAndDisable(client, "Armor transfer could not be verified. Check the inventory before restarting.");
            return;
        }
        armorInventoryIndex = emptyIndex;
        client.setScreen(null);
        state = State.OPEN;
        expectedSyncId = -1;
    }

    private void openInventoryToRestore(MinecraftClient client) {
        if (!(client.player.currentScreenHandler instanceof AnvilScreenHandler)) return;
        client.player.closeHandledScreen();
        client.setScreen(new InventoryScreen(client.player));
        state = State.RESTORE_ARMOR;
        ticks = 0;
    }

    private void restoreEquippedArmor(MinecraftClient client) {
        if (!(client.player.currentScreenHandler instanceof PlayerScreenHandler handler)
                || !(client.currentScreen instanceof InventoryScreen)) return;
        if (equippedArmorSlot < 5 || equippedArmorSlot > 8
                || resultInventoryIndex < 0 || resultInventoryIndex >= 36) {
            finishInventoryRestore(client, "Armor result could not be re-equipped automatically; it remains safely in inventory.");
            return;
        }
        int sourceSlot = playerScreenSlotForInventory(resultInventoryIndex);
        if (sourceSlot < 0 || !handler.getSlot(sourceSlot).hasStack()
                || !handler.getSlot(equippedArmorSlot).getStack().isEmpty()
                || !handler.getSlot(equippedArmorSlot).canInsert(handler.getSlot(sourceSlot).getStack())) {
            finishInventoryRestore(client, "Armor result could not be safely re-equipped; it remains in inventory.");
            return;
        }
        client.interactionManager.clickSlot(handler.syncId, sourceSlot, 0, SlotActionType.PICKUP, client.player);
        client.interactionManager.clickSlot(handler.syncId, equippedArmorSlot, 0, SlotActionType.PICKUP, client.player);
        if (!handler.getCursorStack().isEmpty()) {
            client.interactionManager.clickSlot(handler.syncId, sourceSlot, 0, SlotActionType.PICKUP, client.player);
            finishInventoryRestore(client, "Could not verify armor re-equipping; item was returned to inventory if accepted.");
            return;
        }
        finishInventoryRestore(client, "Successfully enchanted equipped armor and re-equipped it.");
    }

    private void finishInventoryRestore(MinecraftClient client, String message) {
        client.setScreen(null);
        equippedArmorSlot = -1;
        armorInventoryIndex = -1;
        resultInventoryIndex = -1;
        state = State.SEARCH;
        expectedSyncId = -1;
        notify(client, message);
    }

    private int playerScreenSlotForInventory(int inventoryIndex) {
        if (inventoryIndex < 0 || inventoryIndex >= 36) return -1;
        return inventoryIndex < 9 ? 36 + inventoryIndex : inventoryIndex;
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
            pauseAndDisable(client, "Unsafe output destination; output was not taken.");
            return;
        }
        ItemStack resultPreview = handler.getSlot(2).getStack().copy();
        boolean shouldDropMaxedBook = cfg.autoRemoveMaxedBooks
                && resultPreview.isOf(Items.ENCHANTED_BOOK)
                && resultPreview.get(net.minecraft.component.DataComponentTypes.STORED_ENCHANTMENTS) != null
                && resultPreview.get(net.minecraft.component.DataComponentTypes.STORED_ENCHANTMENTS).getSize()
                        >= cfg.maxEnchantmentLines;
        client.interactionManager.clickSlot(handler.syncId, 2, 0, SlotActionType.PICKUP, client.player);
        client.interactionManager.clickSlot(handler.syncId, emptyHandlerSlot, 0,
                SlotActionType.PICKUP, client.player);
        resultWaitTicks = 0;
        leftRefreshUsed = false;
        leftInventoryIndex = -1;
        rightInventoryIndex = -1;
        pendingBookMerge = false;
        if (equippedArmorSlot >= 5 && equippedArmorSlot <= 8) {
            resultInventoryIndex = emptyInventoryIndex;
            state = State.OPEN_INVENTORY_TO_RESTORE;
        } else if (shouldDropMaxedBook) {
            pendingDropInventoryIndex = emptyInventoryIndex;
            state = State.DROP_MAXED_BOOK;
        } else {
            state = State.PREPARE;
        }
    }

    private int findEmptyInventorySlot(MinecraftClient client) {
        int limit = Math.min(36, client.player.getInventory().size());
        for (int i = 0; i < limit; i++) {
            if (client.player.getInventory().getStack(i).isEmpty()) return i;
        }
        return -1;
    }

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
            Object pathing = baritone.getClass().getMethod("getPathingBehavior").invoke(baritone);
            Object isPathing = pathing.getClass().getMethod("isPathing").invoke(pathing);
            if (Boolean.TRUE.equals(isPathing)) return false;
            Object process = baritone.getClass().getMethod("getCustomGoalProcess").invoke(baritone);
            try {
                Object active = process.getClass().getMethod("isActive").invoke(process);
                if (Boolean.TRUE.equals(active)) return false;
            } catch (NoSuchMethodException ignored) { }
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
        } catch (ReflectiveOperationException | LinkageError ignored) { }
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
