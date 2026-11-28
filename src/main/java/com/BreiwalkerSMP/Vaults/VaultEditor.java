package com.BreiwalkerSMP.Vaults;

import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.ItemContainerContents;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemCraftResult;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.Recipe;
import org.bukkit.inventory.StonecuttingRecipe;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Iterator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

/**
 * One player's client-mod editor (PROTOCOL.md v2): their own vault pages, up to 4 shulker panels,
 * their inventory and cursor. Server-authoritative; every method runs on the player's thread.
 */
final class VaultEditor {

    static final int VAULT = 0, PANEL = 1, PLAYER = 2, OUTSIDE = 3, CRAFT = 4, STONECUTTER = 5, ENDER = 6;
    private static final int PANELS = 4, PANEL_SIZE = 27, OFFHAND = 40, GRID = 9, ENDER_SIZE = 27, MAX_CRAFTS = 64;
    private static final Addr CUT_INPUT = new Addr(STONECUTTER, 0, 0);
    private static final int PICKUP = 0, QUICK_MOVE = 1, SWAP = 2, THROW = 3, OPEN_SHULKER = 4, MOVE_ONE = 5, PULL = 6, CRAFT_SHULKER = 7;
    /** Chest shift-click into the player: hotbar first, each scanned from the end. */
    private static final int[] TO_PLAYER_ORDER = new int[36];
    static {
        for (int i = 0; i < 9; i++) TO_PLAYER_ORDER[i] = 8 - i;
        for (int i = 0; i < 27; i++) TO_PLAYER_ORDER[9 + i] = 35 - i;
    }

    record Addr(int area, int index, int slot) { }

    private final Vaults plugin;
    private final ClientBridge bridge;
    private final Player player;
    private final UUID owner;
    private final int pageCount, rows;
    /** panel -> {page, vault slot}, null when free. */
    private final int[][] panels = new int[PANELS][];
    private int focusArea = VAULT, focusIndex = 1;
    private boolean open = true;
    /** Value of every slot written during the current op, as it was before the op. */
    private final Map<Addr, ItemStack> before = new LinkedHashMap<>();
    private final Set<Integer> changedPages = new HashSet<>();
    private final Set<Integer> pendingRefresh = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** Station permissions (stationMask bits 0 / 2 / 7), fixed for the editor's lifetime. */
    private final boolean craftOk, cutOk, enderOk;
    private final ItemStack[] grid = new ItemStack[GRID];
    /** craftShown / cutShown: the result slots as last sent. */
    private ItemStack cutInput, craftShown, cutShown;
    private List<StonecuttingRecipe> cutRecipes = List.of();
    private int cutSelected = -1;
    private boolean cutDirty;
    /** shortcut: built once, so recipes changed by a datapack /reload need a plugin restart. */
    private static volatile List<StonecuttingRecipe> allCutRecipes;

    VaultEditor(Vaults plugin, ClientBridge bridge, Player player) {
        this.plugin = plugin;
        this.bridge = bridge;
        this.player = player;
        this.owner = player.getUniqueId();
        this.pageCount = plugin.pageLimit(owner);
        this.rows = plugin.rows();
        int mask = ClientBridge.stationMask(player);
        this.craftOk = (mask & 1) != 0;
        this.cutOk = (mask & 1 << 2) != 0;
        this.enderOk = (mask & 1 << 7) != 0;
    }

    // ─── Lifecycle ──────────────────────────────────────────────────────

    void open() {
        bridge.sendInfo(player, pageCount);
        sendStation(CRAFT, craftOk, GRID + 1);
        if (cutOk) {
            sendStation(STONECUTTER, true, 2);
            sendCutRecipes();
        }
        sendStation(ENDER, enderOk, ENDER_SIZE);
        for (int p = 1; p <= pageCount; p++) {
            final int page = p;
            plugin.pin(owner, page); // before loading, so the session can't be evicted in between
            plugin.loadSession(owner, page).thenAccept(s -> plugin.runOnPlayer(player, () -> {
                if (open && player.isOnline()) sendPage(page);
            })).exceptionally(ex -> {
                plugin.getLogger().warning("Editor failed to load vault " + owner + " p" + page + ": " + ex);
                return null;
            });
        }
    }

    /** EDITOR_CLOSE, re-open, station, quit or disable: cursor, grid and stonecutter input back to the inventory, panels closed, pages unpinned. */
    void close() {
        if (!open) return;
        open = false;
        ItemStack cur = cursor();
        if (cur != null) {
            player.setItemOnCursor(null);
            give(cur);
        }
        for (int i = 0; i < GRID; i++) {
            ItemStack s = grid[i];
            grid[i] = null;
            if (s != null) give(s);
        }
        ItemStack in = cutInput;
        cutInput = null;
        if (in != null) give(in);
        Arrays.fill(panels, null);
        for (int p = 1; p <= pageCount; p++) {
            Vaults.VaultSession s = plugin.liveSession(owner, p);
            // Every change was already saved when it happened; save touched pages once more anyway.
            if (s != null && changedPages.contains(p)) plugin.saveVaultContent(owner, p, s.inventory);
            plugin.unpin(owner, p);
        }
    }

    void scheduleRefresh(int page) {
        if (page < 1 || page > pageCount || !pendingRefresh.add(page)) return;
        plugin.runOnPlayer(player, () -> {
            pendingRefresh.remove(page);
            if (!open || !player.isOnline()) return;
            withLocks(() -> {
                validatePanels();
                sendPage(page);
                for (int p = 0; p < PANELS; p++)
                    if (panels[p] != null && panels[p][0] == page) sendPanel(p);
            });
        });
    }

    // ─── Client requests ────────────────────────────────────────────────

    void click(Addr a, int action, int button) {
        if (!ready()) return;
        if (action == CRAFT_SHULKER) {
            // Two ops: opening inside the craft op would be closed again by commit() (its vault slot changed).
            run(() -> craftShulker(a));
            if (button > 0) run(() -> openShulker(a, button));
            return;
        }
        if (action == OPEN_SHULKER && button > 0) { // auto-replace: keeps the shift-click focus
            run(() -> openShulker(a, button));
            return;
        }
        run(() -> {
            if (a.area() == VAULT && validVault(a)) { focusArea = VAULT; focusIndex = a.index(); }
            else if (a.area() == PANEL && validPanel(a)) { focusArea = PANEL; focusIndex = a.index(); }
            else if (a.area() == ENDER && valid(a)) { focusArea = ENDER; focusIndex = 0; }
            if (isResult(a)) {
                if (valid(a)) switch (action) {
                    case PICKUP -> takeToCursor(a);
                    case QUICK_MOVE -> quickCraft(a, false);
                    case THROW -> {
                        if (cursor() == null && button == 2) quickCraft(a, true); // Ctrl+Shift+Q: craft all, drop it
                        else if (cursor() == null) takeResult(a, res -> () -> { if (!drop(res)) give(res); });
                    }
                    default -> { }
                }
                return;
            }
            switch (action) {
                case PICKUP -> pickup(a, button);
                case QUICK_MOVE -> quickMove(a, Integer.MAX_VALUE);
                case MOVE_ONE -> quickMove(a, 1);
                case PULL -> pull(a, button);
                case SWAP -> swap(a, button);
                case THROW -> throwFrom(a, button);
                case OPEN_SHULKER -> openShulker(a, 0);
                default -> { }
            }
        });
    }

    void drag(int button, Addr[] addrs) {
        if (!ready() || (button != 0 && button != 1)) return;
        run(() -> {
            ItemStack cur = cursor();
            if (cur == null) return;
            Set<Addr> targets = new LinkedHashSet<>();
            for (Addr a : addrs) {
                if (a.area() == OUTSIDE || !valid(a) || !autoTarget(a, cur)) continue;
                ItemStack s = get(a);
                if (s == null || s.isSimilar(cur)) targets.add(a);
            }
            if (targets.isEmpty()) return;
            if (targets.size() == 1) { pickup(targets.iterator().next(), button); return; }
            if (cur.getAmount() < targets.size()) return; // vanilla: more slots than items does nothing
            int[] existing = new int[targets.size()];
            int i = 0;
            for (Addr a : targets) existing[i++] = amount(get(a));
            int[] out = dragSplit(cur.getAmount(), existing, cur.getMaxStackSize(), button == 0);
            i = 0;
            for (Addr a : targets) {
                if (out[i] != existing[i]) set(a, cur.asQuantity(out[i]));
                i++;
            }
            setCursor(withAmount(cur, out[out.length - 1]));
        });
    }

    void selectRecipe(int index) {
        if (!ready() || !cutOk) return;
        run(() -> {
            if (index < -1 || index >= cutRecipes.size()) return;
            cutSelected = index;
            cutDirty = true;
        });
    }

    void closePanelByClient(int panel) {
        if (panel >= 0 && panel < PANELS && panels[panel] != null) closePanel(panel);
    }

    // ─── Ops ────────────────────────────────────────────────────────────

    private void pickup(Addr a, int button) {
        ItemStack cur = cursor();
        if (a.area() == OUTSIDE) {
            if (cur == null) return;
            int n = button == 0 ? cur.getAmount() : 1;
            if (drop(cur.asQuantity(n))) setCursor(withAmount(cur, cur.getAmount() - n));
            return;
        }
        if (!valid(a)) return;
        ItemStack slot = get(a);
        if (slot == null && cur == null) return;
        if (slot == null) {
            if (!mayPlace(a, cur)) return;
            int n = button == 0 ? Math.min(cur.getAmount(), cur.getMaxStackSize()) : 1;
            set(a, cur.asQuantity(n));
            setCursor(withAmount(cur, cur.getAmount() - n));
        } else if (cur == null) {
            int n = button == 0 ? Math.min(slot.getAmount(), slot.getMaxStackSize()) : (slot.getAmount() + 1) / 2;
            set(a, withAmount(slot, slot.getAmount() - n)); // slot first: a failed write must not dupe
            setCursor(slot.asQuantity(n));
        } else if (slot.isSimilar(cur)) {
            if (!mayPlace(a, cur)) return;
            int n = Math.min(button == 0 ? cur.getAmount() : 1, slot.getMaxStackSize() - slot.getAmount());
            if (n <= 0) return;
            set(a, slot.asQuantity(slot.getAmount() + n));
            setCursor(withAmount(cur, cur.getAmount() - n));
        } else {
            if (!mayPlace(a, cur) || cur.getAmount() > cur.getMaxStackSize()) return;
            set(a, cur);
            setCursor(slot);
        }
    }

    /** The slots on the "other side" of {@code a}: the inventory for vault/panel slots, else the focus container. */
    private List<Addr> otherSide(Addr a) {
        List<Addr> out = new ArrayList<>();
        if (a.area() != PLAYER) {
            for (int i : TO_PLAYER_ORDER) out.add(new Addr(PLAYER, 0, i));
        } else if (focusArea == ENDER) {
            for (int i = 0; i < ENDER_SIZE; i++) out.add(new Addr(ENDER, 0, i));
        } else if (focusArea == PANEL) {
            for (int i = 0; i < PANEL_SIZE; i++) out.add(new Addr(PANEL, focusIndex, i));
        } else {
            for (int i = 0; i < rows * 9; i++) out.add(new Addr(VAULT, focusIndex, i));
        }
        return out;
    }

    /** Shift-click, moving at most {@code limit} items. */
    private void quickMove(Addr a, int limit) {
        if (a.area() == OUTSIDE || !valid(a)) return;
        ItemStack s = get(a);
        if (s == null) return;
        Map<Addr, Integer> plan = new LinkedHashMap<>();
        int moved = plan(a, s, Math.min(s.getAmount(), limit), plan);
        if (moved == 0) return;
        set(a, withAmount(s, s.getAmount() - moved)); // source first: a failed write must not dupe
        plan.forEach((t, n) -> set(t, s.asQuantity(n)));
    }

    /** Fills {@code plan} (target -> new amount) for moving up to {@code want} of {@code s} to the other side of {@code a}, merging first; returns how many fit. */
    private int plan(Addr a, ItemStack s, int want, Map<Addr, Integer> plan) {
        List<Addr> targets = otherSide(a);
        targets.removeIf(t -> !valid(t) || !autoTarget(t, s));
        int left = want, max = s.getMaxStackSize();
        for (int pass = 0; pass < 2 && left > 0; pass++) {
            for (Addr t : targets) {
                if (left <= 0) break;
                ItemStack d = get(t);
                if (pass == 0 ? (d == null || !d.isSimilar(s)) : d != null) continue;
                int has = amount(d), n = Math.min(left, max - has);
                if (n <= 0) continue;
                plan.put(t, has + n);
                left -= n;
            }
        }
        return want - left;
    }

    // ─── Result slots (CRAFT 9, STONECUTTER 1) ──────────────────────────

    /**
     * Takes one craft from result slot {@code a}: {@code giver} sees the result and returns how to
     * hand it out, or null if there is no room. Inputs are consumed before the giver runs.
     */
    private boolean takeResult(Addr a, Function<ItemStack, Runnable> giver) {
        if (a.area() == CRAFT) {
            // The player variant fires PrepareItemCraftEvent and honours limited crafting, like a real table.
            ItemCraftResult r = Bukkit.craftItemResult(gridCopy(), player.getWorld(), player);
            ItemStack res = norm(r.getResult());
            Runnable give = res == null ? null : giver.apply(res);
            if (give == null) return false;
            ItemStack[] was = grid.clone(), m = r.getResultingMatrix();
            for (int i = 0; i < GRID; i++) set(new Addr(CRAFT, 0, i), i < m.length ? m[i] : null);
            for (int i = 0; i < GRID; i++) if (was[i] != null && grid[i] == null) refill(i, was[i]);
            for (ItemStack o : r.getOverflowItems()) if (norm(o) != null) give(o);
            give.run();
            return true;
        }
        ItemStack res = cutResult();
        Runnable give = res == null ? null : giver.apply(res);
        if (give == null) return false;
        set(CUT_INPUT, withAmount(cutInput, cutInput.getAmount() - 1));
        give.run();
        return true;
    }

    /** A grid slot ran out: up to a full stack of the same item, from the focus container first, then open panels, then every vault page. */
    private void refill(int i, ItemStack like) {
        Addr dst = new Addr(CRAFT, 0, i);
        int have = 0, need = like.getMaxStackSize();
        Set<Addr> sources = new LinkedHashSet<>(otherSide(new Addr(PLAYER, 0, 0)));
        for (int p = 0; p < PANELS; p++)
            for (int s = 0; s < PANEL_SIZE; s++) sources.add(new Addr(PANEL, p, s));
        for (int page = 1; page <= pageCount; page++)
            for (int s = 0; s < rows * 9; s++) sources.add(new Addr(VAULT, page, s));
        for (Addr src : sources) {
            if (need <= 0) break;
            if (!valid(src) || (src.area() == VAULT && panelAt(src.index(), src.slot()) >= 0)) continue;
            ItemStack s = get(src);
            if (s == null || !s.isSimilar(like)) continue;
            int n = Math.min(need, s.getAmount());
            set(src, withAmount(s, s.getAmount() - n)); // source first: a failed write must not dupe
            have += n;
            need -= n;
            set(dst, s.asQuantity(have));
        }
    }

    private void takeToCursor(Addr a) {
        ItemStack cur = cursor();
        takeResult(a, res -> {
            if (cur == null) return () -> setCursor(res);
            int n = cur.getAmount() + res.getAmount();
            return cur.isSimilar(res) && n <= cur.getMaxStackSize() ? () -> setCursor(cur.asQuantity(n)) : null;
        });
    }

    /**
     * Shift-click on a result: crafts into the inventory (or, {@code toFloor}, drops each craft) until the
     * result changes, the inputs run out or a whole result doesn't fit.
     */
    private void quickCraft(Addr a, boolean toFloor) {
        ItemStack[] first = new ItemStack[1];
        for (int i = 0; i < MAX_CRAFTS; i++) {
            boolean took = takeResult(a, res -> {
                if (first[0] != null && !first[0].equals(res)) return null;
                first[0] = res;
                if (toFloor) return () -> { if (!drop(res)) give(res); };
                Map<Addr, Integer> plan = new LinkedHashMap<>();
                if (plan(a, res, res.getAmount(), plan) < res.getAmount()) return null;
                return () -> plan.forEach((t, n) -> set(t, res.asQuantity(n)));
            });
            if (!took) return;
        }
    }

    private ItemStack[] gridCopy() {
        ItemStack[] m = new ItemStack[GRID];
        for (int i = 0; i < GRID; i++) m[i] = grid[i] == null ? ItemStack.empty() : grid[i].clone();
        return m;
    }

    /** The world-only variant fires no events and consumes nothing: safe to call after every change. */
    private ItemStack craftPreview() {
        return norm(Bukkit.craftItemResult(gridCopy(), player.getWorld()).getResult());
    }

    private ItemStack cutResult() {
        return cutInput == null || cutSelected < 0 ? null : norm(cutRecipes.get(cutSelected).getResult());
    }

    private static List<StonecuttingRecipe> recipesFor(ItemStack input) {
        if (input == null) return List.of();
        List<StonecuttingRecipe> all = allCutRecipes;
        if (all == null) {
            List<StonecuttingRecipe> l = new ArrayList<>();
            for (Iterator<Recipe> it = Bukkit.recipeIterator(); it.hasNext(); )
                if (it.next() instanceof StonecuttingRecipe r) l.add(r);
            l.sort(Comparator.comparing(r -> r.getResult().getType().getKey().toString()));
            allCutRecipes = all = List.copyOf(l);
        }
        return all.stream().filter(r -> r.getInputChoice().test(input)).toList();
    }

    /** Pulls matching items from the other side into {@code a}: button 0 = one item, 1 = until the stack is full. */
    private void pull(Addr a, int button) {
        if (a.area() == OUTSIDE || !valid(a)) return;
        ItemStack d = get(a);
        if (d == null || !autoTarget(a, d)) return;
        int need = Math.min(button == 1 ? Integer.MAX_VALUE : 1, d.getMaxStackSize() - d.getAmount());
        int have = d.getAmount();
        for (Addr src : otherSide(a)) {
            if (need <= 0) break;
            if (!valid(src) || (src.area() == VAULT && panelAt(src.index(), src.slot()) >= 0)) continue;
            ItemStack s = get(src);
            if (s == null || !s.isSimilar(d)) continue;
            int n = Math.min(need, s.getAmount());
            set(src, withAmount(s, s.getAmount() - n)); // source first: a failed write must not dupe
            have += n;
            need -= n;
            set(a, d.asQuantity(have));
        }
    }

    private void swap(Addr a, int button) {
        if ((button < 0 || button > 8) && button != OFFHAND) return;
        Addr b = new Addr(PLAYER, 0, button);
        if (a.area() == OUTSIDE || !valid(a) || a.equals(b)) return;
        ItemStack x = get(a), h = get(b);
        if (x == null && h == null) return;
        if (h != null && !mayPlace(a, h)) return;
        set(a, h);
        set(b, x);
    }

    private void throwFrom(Addr a, int button) {
        if (cursor() != null || a.area() == OUTSIDE || !valid(a)) return;
        ItemStack s = get(a);
        if (s == null) return;
        int n = button == 1 ? s.getAmount() : 1;
        if (drop(s.asQuantity(n))) set(a, withAmount(s, s.getAmount() - n));
    }

    /** button 0: first free panel, and an open shulker toggles closed. button 1..4: into panel button-1, replacing it. */
    private void openShulker(Addr a, int button) {
        if (a.area() != VAULT || !validVault(a) || button < 0 || button > PANELS) return;
        int shown = panelAt(a.index(), a.slot());
        if (shown >= 0) { if (button == 0) closePanel(shown); return; }
        if (!isOpenableShulker(get(a))) return;
        if (button > 0) {
            int t = button - 1;
            boolean focused = focusArea == PANEL && focusIndex == t;
            if (panels[t] != null) closePanel(t);
            panels[t] = new int[] { a.index(), a.slot() };
            sendPanel(t);
            if (focused) { focusArea = PANEL; focusIndex = t; }
            return;
        }
        for (int p = 0; p < PANELS; p++) {
            if (panels[p] == null) {
                panels[p] = new int[] { a.index(), a.slot() };
                sendPanel(p);
                return;
            }
        }
    }

    /** Vanilla recipe (2 shulker shells + 1 chest) from anywhere in the vault, into the empty vault slot {@code a}. */
    private void craftShulker(Addr a) {
        if (!craftOk || a.area() != VAULT || !validVault(a) || get(a) != null) return;
        if (vaultCount(Material.SHULKER_SHELL) < 2 || vaultCount(Material.CHEST) < 1) return;
        vaultTake(Material.SHULKER_SHELL, 2);
        vaultTake(Material.CHEST, 1);
        set(a, new ItemStack(Material.SHULKER_BOX));
    }

    private List<Addr> vaultSlots() {
        List<Addr> out = new ArrayList<>();
        for (int p = 1; p <= pageCount; p++)
            for (int s = 0; s < rows * 9; s++) {
                Addr b = new Addr(VAULT, p, s);
                if (validVault(b)) out.add(b);
            }
        return out;
    }

    private int vaultCount(Material m) {
        int n = 0;
        for (Addr b : vaultSlots()) { ItemStack s = get(b); if (s != null && s.getType() == m) n += s.getAmount(); }
        return n;
    }

    private void vaultTake(Material m, int n) {
        for (Addr b : vaultSlots()) {
            if (n <= 0) return;
            ItemStack s = get(b);
            if (s == null || s.getType() != m) continue;
            int take = Math.min(n, s.getAmount());
            set(b, withAmount(s, s.getAmount() - take));
            n -= take;
        }
    }

    // ─── Op plumbing ────────────────────────────────────────────────────

    /** Editor ops only while no other container is open (the cursor then belongs to the inventory menu). */
    private boolean ready() {
        return open && player.isOnline() && player.getOpenInventory().getType() == InventoryType.CRAFTING;
    }

    private void run(Runnable op) {
        withLocks(() -> {
            validatePanels();
            try { op.run(); } finally { commit(); }
        });
    }

    private void withLocks(Runnable r) {
        List<ReentrantLock> held = new ArrayList<>();
        try {
            for (int p = 1; p <= pageCount; p++) {
                Vaults.VaultSession s = plugin.liveSession(owner, p);
                if (s != null) { s.lock.lock(); held.add(s.lock); }
            }
            r.run();
        } finally {
            for (ReentrantLock l : held) l.unlock();
        }
    }

    /** Sends what changed, closes panels whose shulker changed, saves touched pages. */
    private void commit() {
        Map<Addr, ItemStack> changed = new LinkedHashMap<>();
        for (Map.Entry<Addr, ItemStack> e : before.entrySet()) {
            if (e.getKey().area() == PANEL && panels[e.getKey().index()] == null) continue;
            ItemStack now = get(e.getKey());
            if (!Objects.equals(e.getValue(), now)) changed.put(e.getKey(), now);
        }
        ItemStack oldCut = before.get(CUT_INPUT);
        before.clear();
        commitStations(changed, oldCut);
        Set<Integer> pages = new TreeSet<>();
        Set<Addr> vaultSlots = new LinkedHashSet<>();
        for (Addr a : changed.keySet()) {
            if (a.area() != VAULT) continue;
            int p = panelAt(a.index(), a.slot());
            if (p >= 0) closePanel(p); // its shulker was picked up, moved, swapped or thrown
        }
        for (Map.Entry<Addr, ItemStack> e : changed.entrySet()) {
            Addr a = e.getKey();
            if (a.area() == VAULT) {
                vaultSlots.add(a);
            } else if (a.area() == PANEL && panels[a.index()] != null) {
                bridge.sendSlot(player, PANEL, a.index(), a.slot(), e.getValue());
                vaultSlots.add(new Addr(VAULT, panels[a.index()][0], panels[a.index()][1]));
            }
        }
        for (Addr a : vaultSlots) {
            bridge.sendSlot(player, VAULT, a.index(), a.slot(), get(a));
            pages.add(a.index());
        }
        for (int page : pages) {
            Vaults.VaultSession s = plugin.liveSession(owner, page);
            if (s != null) plugin.saveVaultContent(owner, page, s.inventory);
            changedPages.add(page);
        }
    }

    /** SLOT for changed station slots, then the derived results and stonecutter list. */
    private void commitStations(Map<Addr, ItemStack> changed, ItemStack oldCut) {
        boolean gridChanged = false;
        for (Map.Entry<Addr, ItemStack> e : changed.entrySet()) {
            Addr a = e.getKey();
            if (a.area() < CRAFT) continue;
            bridge.sendSlot(player, a.area(), a.index(), a.slot(), e.getValue());
            gridChanged |= a.area() == CRAFT;
        }
        if (gridChanged) {
            ItemStack r = craftPreview();
            if (!Objects.equals(r, craftShown)) bridge.sendSlot(player, CRAFT, 0, GRID, craftShown = r);
        }
        if (changed.containsKey(CUT_INPUT)) {
            List<StonecuttingRecipe> list = recipesFor(cutInput);
            boolean sameItem = oldCut != null && cutInput != null && oldCut.getType() == cutInput.getType();
            // A count change keeps the selection; a different item (or a different list) resets it.
            int sel = sameItem && list.equals(cutRecipes) ? cutSelected : -1;
            cutDirty |= sel != cutSelected || !list.equals(cutRecipes);
            cutSelected = sel;
            cutRecipes = list;
        }
        if (cutDirty) sendCutRecipes();
        cutDirty = false;
        ItemStack r = cutResult();
        if (!Objects.equals(r, cutShown)) bridge.sendSlot(player, STONECUTTER, 0, 1, cutShown = r);
    }

    private void sendStation(int area, boolean permitted, int size) {
        if (!permitted) return;
        ItemStack[] items = new ItemStack[size];
        for (int i = 0; i < size; i++) items[i] = get(new Addr(area, 0, i));
        bridge.sendContainer(player, area, items);
    }

    private void sendCutRecipes() {
        bridge.sendStonecutterRecipes(player, cutSelected, cutRecipes.stream().map(StonecuttingRecipe::getResult).toList());
    }

    private void validatePanels() {
        for (int p = 0; p < PANELS; p++) {
            if (panels[p] == null) continue;
            Inventory inv = inventory(panels[p][0]);
            if (inv == null || !isOpenableShulker(inv.getItem(panels[p][1]))) closePanel(p);
        }
    }

    private void closePanel(int p) {
        int page = panels[p][0];
        panels[p] = null;
        bridge.sendPanelClosed(player, p);
        if (focusArea == PANEL && focusIndex == p) { focusArea = VAULT; focusIndex = page; }
    }

    private int panelAt(int page, int slot) {
        for (int p = 0; p < PANELS; p++)
            if (panels[p] != null && panels[p][0] == page && panels[p][1] == slot) return p;
        return -1;
    }

    private void sendPage(int page) {
        Inventory inv = inventory(page);
        if (inv != null) bridge.sendPageNow(player, page, rows * 9, plugin.snapshot(inv));
    }

    private void sendPanel(int p) {
        bridge.sendPanel(player, p, panels[p][0], panels[p][1], panelItems(p));
    }

    // ─── Slot access ────────────────────────────────────────────────────

    private Inventory inventory(int page) {
        Vaults.VaultSession s = plugin.liveSession(owner, page);
        return s != null ? s.inventory : null;
    }

    private boolean valid(Addr a) {
        return switch (a.area()) {
            case VAULT -> validVault(a);
            case PANEL -> validPanel(a);
            case PLAYER -> (a.slot() >= 0 && a.slot() <= 35) || a.slot() == OFFHAND;
            case CRAFT -> craftOk && a.slot() >= 0 && a.slot() <= GRID;
            case STONECUTTER -> cutOk && (a.slot() == 0 || a.slot() == 1);
            case ENDER -> enderOk && a.slot() >= 0 && a.slot() < ENDER_SIZE;
            default -> false;
        };
    }

    private boolean validVault(Addr a) {
        int size = rows * 9, s = a.slot();
        return a.index() >= 1 && a.index() <= pageCount && inventory(a.index()) != null
                && s >= 0 && s < size && s != size - 9 && s != size - 1;
    }

    private boolean validPanel(Addr a) {
        return a.index() >= 0 && a.index() < PANELS && panels[a.index()] != null
                && a.slot() >= 0 && a.slot() < PANEL_SIZE;
    }

    /** Vanilla slot rules: no shulker boxes inside shulker boxes, nothing into a result slot. */
    private boolean mayPlace(Addr a, ItemStack s) {
        return !isResult(a) && (a.area() != PANEL || !isShulker(s));
    }

    private static boolean isResult(Addr a) {
        return (a.area() == CRAFT && a.slot() == GRID) || (a.area() == STONECUTTER && a.slot() == 1);
    }

    /** Targets for shift-click and drag also skip a vault slot whose shulker is open in a panel. */
    private boolean autoTarget(Addr a, ItemStack s) {
        return mayPlace(a, s) && !(a.area() == VAULT && panelAt(a.index(), a.slot()) >= 0);
    }

    private ItemStack get(Addr a) {
        return switch (a.area()) {
            case VAULT -> norm(inventory(a.index()).getItem(a.slot()));
            case PANEL -> panelItems(a.index())[a.slot()];
            case PLAYER -> norm(player.getInventory().getItem(a.slot()));
            case CRAFT -> norm(a.slot() == GRID ? craftShown : grid[a.slot()]);
            case STONECUTTER -> norm(a.slot() == 1 ? cutShown : cutInput);
            case ENDER -> norm(player.getEnderChest().getItem(a.slot()));
            default -> null;
        };
    }

    private void set(Addr a, ItemStack s) {
        if (!before.containsKey(a)) before.put(a, get(a));
        switch (a.area()) {
            case VAULT -> inventory(a.index()).setItem(a.slot(), s);
            case PANEL -> {
                // Written straight into the shulker item in its vault slot.
                int[] pn = panels[a.index()];
                Inventory inv = inventory(pn[0]);
                ItemStack box = inv.getItem(pn[1]).clone();
                ItemStack[] items = contents(box);
                items[a.slot()] = s;
                List<ItemStack> list = new ArrayList<>(PANEL_SIZE);
                for (ItemStack it : items) list.add(it == null ? ItemStack.empty() : it);
                box.setData(DataComponentTypes.CONTAINER, ItemContainerContents.containerContents(list));
                inv.setItem(pn[1], box);
            }
            case PLAYER -> player.getInventory().setItem(a.slot(), s);
            case CRAFT -> { if (a.slot() < GRID) grid[a.slot()] = norm(s); } // results are derived, never written
            case STONECUTTER -> { if (a.slot() == 0) cutInput = norm(s); }
            case ENDER -> player.getEnderChest().setItem(a.slot(), s);
            default -> { }
        }
    }

    private ItemStack[] panelItems(int p) {
        return contents(inventory(panels[p][0]).getItem(panels[p][1]));
    }

    private static ItemStack[] contents(ItemStack box) {
        ItemStack[] out = new ItemStack[PANEL_SIZE];
        ItemContainerContents c = box == null ? null : box.getData(DataComponentTypes.CONTAINER);
        if (c == null) return out;
        List<ItemStack> list = c.contents();
        for (int i = 0; i < Math.min(PANEL_SIZE, list.size()); i++) out[i] = norm(list.get(i));
        return out;
    }

    private ItemStack cursor() { return norm(player.getItemOnCursor()); }

    private void setCursor(ItemStack s) { player.setItemOnCursor(s); }

    /** Into the inventory, dropping at the player what doesn't fit. */
    private void give(ItemStack s) {
        for (ItemStack left : player.getInventory().addItem(s).values())
            if (!drop(left)) player.getWorld().dropItem(player.getLocation(), left);
    }

    /** Drops like the player threw it; false if nothing was dropped (the caller then keeps the item). */
    private boolean drop(ItemStack s) {
        return player.dropItem(s) != null;
    }

    private static boolean isShulker(ItemStack s) {
        return s != null && Tag.ITEMS_SHULKER_BOXES.isTagged(s.getType());
    }

    /** A stack of several shulkers would multiply the contents, so only single ones open. */
    private static boolean isOpenableShulker(ItemStack s) {
        return isShulker(s) && s.getAmount() == 1;
    }

    private static ItemStack norm(ItemStack s) {
        return s == null || s.isEmpty() ? null : s.clone();
    }

    private static int amount(ItemStack s) { return s == null ? 0 : s.getAmount(); }

    private static ItemStack withAmount(ItemStack s, int n) { return n <= 0 ? null : s.asQuantity(n); }

    // ─── Pure math (self-checked on enable) ─────────────────────────────

    /**
     * Vanilla quick-craft drag: new amounts for each slot; the last element is what stays on the
     * cursor. Caller guarantees {@code cursor >= existing.length}.
     */
    static int[] dragSplit(int cursor, int[] existing, int max, boolean even) {
        int n = existing.length, per = even ? cursor / n : 1, left = cursor;
        int[] out = new int[n + 1];
        for (int i = 0; i < n; i++) {
            int j = existing[i], l = Math.max(j, Math.min(per + j, max));
            left -= l - j;
            out[i] = l;
        }
        out[n] = left;
        return out;
    }

    static void selfCheck() {
        check(dragSplit(10, new int[] { 0, 0, 0 }, 64, true), 3, 3, 3, 1);
        check(dragSplit(10, new int[] { 62, 0 }, 64, true), 64, 5, 3);
        check(dragSplit(3, new int[] { 0, 5 }, 64, false), 1, 6, 1);
        check(dragSplit(4, new int[] { 16, 0 }, 16, true), 16, 2, 2);
        check(dragSplit(64, new int[] { 70, 0 }, 64, true), 70, 32, 32); // oversized slot is never shrunk
    }

    private static void check(int[] got, int... want) {
        if (!Arrays.equals(got, want))
            throw new AssertionError("dragSplit " + Arrays.toString(got) + " != " + Arrays.toString(want));
    }
}
