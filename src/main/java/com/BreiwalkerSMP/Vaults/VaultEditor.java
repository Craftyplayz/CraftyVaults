package com.BreiwalkerSMP.Vaults;

import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.ItemContainerContents;
import org.bukkit.Tag;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.Arrays;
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

/**
 * One player's client-mod editor (PROTOCOL.md v2): their own vault pages, up to 4 shulker panels,
 * their inventory and cursor. Server-authoritative; every method runs on the player's thread.
 */
final class VaultEditor {

    static final int VAULT = 0, PANEL = 1, PLAYER = 2, OUTSIDE = 3;
    private static final int PANELS = 4, PANEL_SIZE = 27, OFFHAND = 40;
    private static final int PICKUP = 0, QUICK_MOVE = 1, SWAP = 2, THROW = 3, OPEN_SHULKER = 4;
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

    VaultEditor(Vaults plugin, ClientBridge bridge, Player player) {
        this.plugin = plugin;
        this.bridge = bridge;
        this.player = player;
        this.owner = player.getUniqueId();
        this.pageCount = plugin.pageLimit(owner);
        this.rows = plugin.rows();
    }

    // ─── Lifecycle ──────────────────────────────────────────────────────

    void open() {
        bridge.sendInfo(player, pageCount);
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

    /** EDITOR_CLOSE, re-open or quit: cursor back to the inventory, panels closed, pages unpinned. */
    void close() {
        if (!open) return;
        open = false;
        ItemStack cur = cursor();
        if (cur != null) {
            player.setItemOnCursor(null);
            for (ItemStack left : player.getInventory().addItem(cur).values())
                if (!drop(left)) player.getWorld().dropItem(player.getLocation(), left);
        }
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
        run(() -> {
            if (a.area() == VAULT && validVault(a)) { focusArea = VAULT; focusIndex = a.index(); }
            else if (a.area() == PANEL && validPanel(a)) { focusArea = PANEL; focusIndex = a.index(); }
            switch (action) {
                case PICKUP -> pickup(a, button);
                case QUICK_MOVE -> quickMove(a);
                case SWAP -> swap(a, button);
                case THROW -> throwFrom(a, button);
                case OPEN_SHULKER -> openShulker(a);
                default -> { }
            }
        });    }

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

    private void quickMove(Addr a) {
        if (a.area() == OUTSIDE || !valid(a)) return;
        ItemStack s = get(a);
        if (s == null) return;
        List<Addr> targets = new ArrayList<>();
        if (a.area() != PLAYER) {
            for (int i : TO_PLAYER_ORDER) targets.add(new Addr(PLAYER, 0, i));
        } else if (focusArea == PANEL) {
            for (int i = 0; i < PANEL_SIZE; i++) targets.add(new Addr(PANEL, focusIndex, i));
        } else {
            for (int i = 0; i < rows * 9; i++) targets.add(new Addr(VAULT, focusIndex, i));
        }
        targets.removeIf(t -> !valid(t) || !autoTarget(t, s));
        int left = s.getAmount(), max = s.getMaxStackSize();
        Map<Addr, Integer> plan = new LinkedHashMap<>();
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
        if (plan.isEmpty()) return;
        set(a, withAmount(s, left)); // source first: a failed write must not dupe
        plan.forEach((t, n) -> set(t, s.asQuantity(n)));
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

    private void openShulker(Addr a) {
        if (a.area() != VAULT || !validVault(a)) return;
        int shown = panelAt(a.index(), a.slot());
        if (shown >= 0) { closePanel(shown); return; }
        if (!isOpenableShulker(get(a))) return;
        for (int p = 0; p < PANELS; p++) {
            if (panels[p] == null) {
                panels[p] = new int[] { a.index(), a.slot() };
                sendPanel(p);
                return;
            }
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
        before.clear();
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

    /** Vanilla slot rule: no shulker boxes inside shulker boxes. */
    private boolean mayPlace(Addr a, ItemStack s) {
        return a.area() != PANEL || !isShulker(s);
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
