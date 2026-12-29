package pl.goldbot;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.recipebook.RecipeCollection;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.util.context.ContextMap;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.CraftingMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.display.RecipeDisplayEntry;
import net.minecraft.world.item.crafting.display.SlotDisplayContext;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.glfw.GLFW;

public class GoldBot implements ClientModInitializer {
    // ===== USTAWIENIA =====
    private static final int DELAY = 5;      // akcja co tyle ticków (20 ticków = 1 s)
    private static final int OPEN_DELAY = 10; // czas na otwarcie bloku przez serwer
    private static final int CHEST_MIN = 576; // od tylu sztabek w skrzynce robi bloki
    private static final int TIMEOUT = 200;  // po tylu tickach czekania bot się zatrzyma

    private static final String NUGGET = "gold_nugget";
    private static final String INGOT = "gold_ingot";
    private static final String BLOCK = "gold_block";

    // kolejne kliknięcia w /sklep: przedmiot i wymagana ilość w slocie (0 = dowolna)
    private static final String[] SHOP_ITEMS = {"rotten_flesh", NUGGET, "lime_stained_glass", NUGGET};
    private static final int[] SHOP_COUNTS = {0, 0, 64, 36};

    private enum State { SHOP_COMMAND, SHOP_CLICK, SHOP_CLOSE, OPEN_TABLE, CRAFT_INGOTS, CRAFT_BLOCKS,
        CLOSE_TABLE, OPEN_CHEST, DEPOSIT, CHECK_CHEST, CLOSE_CHEST }

    private boolean running, startWasDown;
    private State state;
    private int wait, waited, shopStep;
    private boolean craftAgain;

    @Override
    public void onInitializeClient() {
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
    }

    private void tick(Minecraft mc) {
        // Klawisze czytane bezpośrednio, żeby działały też przy otwartym GUI
        boolean start = InputConstants.isKeyDown(mc.getWindow(), GLFW.GLFW_KEY_F12);
        boolean stop = InputConstants.isKeyDown(mc.getWindow(), GLFW.GLFW_KEY_F10);
        LocalPlayer p = mc.player;
        if (p == null || mc.gameMode == null) {
            running = false;
            return;
        }
        if (stop && running) stop(p, "zatrzymany (F10)");
        if (start && !startWasDown && !running) {
            running = true;
            craftAgain = false;
            if (p.containerMenu != p.inventoryMenu) p.closeContainer();
            go(State.SHOP_COMMAND);
            say(p, "start");
        }
        startWasDown = start;
        if (!running) return;
        if (wait > 0) {
            wait--;
            return;
        }
        if (++waited > TIMEOUT / DELAY) {
            stop(p, "przekroczony czas na etapie " + state);
            return;
        }
        wait = DELAY - 1;
        step(mc, p);
    }

    private void step(Minecraft mc, LocalPlayer p) {
        AbstractContainerMenu menu = p.containerMenu;
        boolean open = menu != p.inventoryMenu;
        switch (state) {
            case SHOP_COMMAND -> {
                p.connection.sendCommand("sklep");
                shopStep = 0;
                go(State.SHOP_CLICK);
            }
            case SHOP_CLICK -> {
                if (!open) return;
                for (Slot s : menu.slots) {
                    if (s.container == p.getInventory()) continue;
                    ItemStack it = s.getItem();
                    if (is(it, SHOP_ITEMS[shopStep])
                            && (SHOP_COUNTS[shopStep] == 0 || it.getCount() == SHOP_COUNTS[shopStep])) {
                        click(mc, p, s.index, 0, ContainerInput.PICKUP);
                        shopStep++;
                        go(shopStep == SHOP_ITEMS.length ? State.SHOP_CLOSE : State.SHOP_CLICK);
                        return;
                    }
                }
            }
            case SHOP_CLOSE -> {
                if (open) p.closeContainer();
                go(State.OPEN_TABLE);
            }
            case OPEN_TABLE -> {
                if (menu instanceof CraftingMenu) go(State.CRAFT_INGOTS);
                else if (!open) {
                    if (use(mc, p, "crafting_table")) wait = OPEN_DELAY;
                    else stop(p, "nie widzę crafting table obok");
                }
            }
            case CRAFT_INGOTS -> craft(mc, p, NUGGET, State.CRAFT_BLOCKS);
            case CRAFT_BLOCKS -> craft(mc, p, INGOT, State.CLOSE_TABLE);
            case CLOSE_TABLE -> {
                p.closeContainer();
                go(State.OPEN_CHEST);
            }
            case OPEN_CHEST -> {
                if (open) {
                    go(State.DEPOSIT);
                    wait = 4; // czekamy na zawartość skrzynki
                } else if (use(mc, p, "chest", "trapped_chest", "barrel")) wait = OPEN_DELAY;
                else stop(p, "nie widzę skrzynki obok");
            }
            case DEPOSIT -> {
                if (!open) {
                    go(State.OPEN_CHEST);
                    return;
                }
                for (Slot s : menu.slots) {
                    if (s.container == p.getInventory() && (is(s.getItem(), BLOCK) || is(s.getItem(), INGOT))) {
                        click(mc, p, s.index, 0, ContainerInput.QUICK_MOVE);
                    }
                }
                go(State.CHECK_CHEST);
                wait = 4;
            }
            case CHECK_CHEST -> {
                if (count(p, menu, BLOCK, true) > 0 || count(p, menu, INGOT, true) > 0) {
                    stop(p, "skrzynka jest pełna");
                    return;
                }
                craftAgain = count(p, menu, INGOT, false) >= CHEST_MIN;
                if (craftAgain) {
                    for (Slot s : menu.slots) {
                        if (s.container != p.getInventory() && is(s.getItem(), INGOT)) {
                            click(mc, p, s.index, 0, ContainerInput.QUICK_MOVE);
                        }
                    }
                }
                go(State.CLOSE_CHEST);
            }
            case CLOSE_CHEST -> {
                p.closeContainer();
                go(craftAgain ? State.OPEN_TABLE : State.SHOP_COMMAND);
            }
        }
    }

    /** Shift+LPM na recepturze w książce, potem shift+LPM na wyniku; powtarza do końca. */
    private void craft(Minecraft mc, LocalPlayer p, String input, State next) {
        if (!(p.containerMenu instanceof CraftingMenu menu)) {
            stop(p, "crafting table się zamknął");
            return;
        }
        if (menu.getSlot(0).hasItem()) {
            click(mc, p, 0, 0, ContainerInput.QUICK_MOVE);
            waited = 0;
            return;
        }
        int total = count(p, menu, input, true);
        for (int i = 1; i <= 9; i++) {
            ItemStack it = menu.getSlot(i).getItem();
            if (is(it, input)) total += it.getCount();
        }
        if (total < 9) {
            go(next);
            return;
        }
        String output = input.equals(NUGGET) ? INGOT : BLOCK;
        ContextMap context = SlotDisplayContext.fromLevel(mc.level);
        for (RecipeCollection collection : p.getRecipeBook().getCollections()) {
            for (RecipeDisplayEntry entry : collection.getRecipes()) {
                // 9 składników: odróżnia sztabki z bryłek od sztabek z bloku
                if (entry.craftingRequirements().map(r -> r.size() == 9).orElse(false)
                        && entry.resultItems(context).stream().anyMatch(r -> is(r, output))) {
                    mc.gameMode.handlePlaceRecipe(menu.containerId, entry.id(), true);
                    return;
                }
            }
        }
        stop(p, "brak receptury w książce: " + output);
    }

    /** Prawy klik na najbliższy blok o podanym id (w zasięgu ręki). */
    private boolean use(Minecraft mc, LocalPlayer p, String... ids) {
        BlockPos center = p.blockPosition();
        Vec3 eye = p.getEyePosition();
        BlockPos found = null;
        double bestDist = 4.5 * 4.5;
        for (BlockPos pos : BlockPos.betweenClosed(center.offset(-4, -2, -4), center.offset(4, 3, 4))) {
            String id = BuiltInRegistries.BLOCK.getKey(p.level().getBlockState(pos).getBlock()).getPath();
            for (String wanted : ids) {
                double dist = eye.distanceToSqr(Vec3.atCenterOf(pos));
                if (id.equals(wanted) && dist < bestDist) {
                    found = pos.immutable();
                    bestDist = dist;
                }
            }
        }
        if (found == null) return false;
        Vec3 target = Vec3.atCenterOf(found);
        p.lookAt(EntityAnchorArgument.Anchor.EYES, target);
        Direction face = Direction.getApproximateNearest(eye.subtract(target));
        mc.gameMode.useItemOn(p, InteractionHand.MAIN_HAND, new BlockHitResult(target, face, found, false));
        return true;
    }

    private static boolean is(ItemStack stack, String id) {
        return !stack.isEmpty() && BuiltInRegistries.ITEM.getKey(stack.getItem()).getPath().equals(id);
    }

    private static int count(LocalPlayer p, AbstractContainerMenu menu, String id, boolean inInventory) {
        int sum = 0;
        for (Slot s : menu.slots) {
            if ((s.container == p.getInventory()) == inInventory && is(s.getItem(), id)) sum += s.getItem().getCount();
        }
        return sum;
    }

    private static void click(Minecraft mc, LocalPlayer p, int slot, int button, ContainerInput type) {
        mc.gameMode.handleContainerInput(p.containerMenu.containerId, slot, button, type, p);
    }

    private void go(State next) {
        if (next != state || next == State.SHOP_CLICK) waited = 0;
        state = next;
    }

    private void stop(LocalPlayer p, String reason) {
        running = false;
        if (p.containerMenu != p.inventoryMenu) p.closeContainer();
        say(p, reason);
    }

    private static void say(LocalPlayer p, String text) {
        p.sendSystemMessage(Component.literal("[GoldBot] " + text));
    }
}
