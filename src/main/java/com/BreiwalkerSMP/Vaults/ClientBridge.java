package com.BreiwalkerSMP.Vaults;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.messaging.PluginMessageListener;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/** Plugin-message bridge for the CraftyVaults client mod. Wire format: see PROTOCOL.md. */
final class ClientBridge implements PluginMessageListener {

    static final String CHANNEL = "craftyvaults:main";
    static final int PROTOCOL_VERSION = 2;

    private static final int C_HELLO = 0, C_REQUEST_PAGE = 1, C_OPEN_PAGE = 2, C_EDITOR_OPEN = 3,
            C_CLICK = 4, C_DRAG = 5, C_PANEL_CLOSE = 6, C_EDITOR_CLOSE = 7, C_OPEN_STATION = 8, C_STONECUTTER_SELECT = 9;
    /** Station index -> permission suffix (vaults.station.<name>). Order is part of the protocol. */
    static final String[] STATIONS = { "crafting", "anvil", "stonecutter", "smithing", "grindstone", "loom", "cartography", "enderchest" };
    static final int S_INFO = 0, S_PAGE = 1, S_SLOT = 2, S_PANEL = 3, S_PANEL_CLOSED = 4, S_OPEN_EDITOR = 5, S_CONTAINER = 6, S_STONECUTTER_RECIPES = 7;
    private static final int MAX_REQUESTS_PER_SECOND = 200;
    private static final int MAX_DRAG_SLOTS = 200;
    private static final int MAX_MESSAGE_BYTES = 1_000_000;

    private final Vaults plugin;
    /** player -> {window start second, requests in window} */
    private final Map<UUID, long[]> rate = new ConcurrentHashMap<>();
    /** Players that sent a v2 HELLO this session. */
    private final Set<UUID> modded = ConcurrentHashMap.newKeySet();
    private final Map<UUID, VaultEditor> editors = new ConcurrentHashMap<>();
    /** Players in a station menu opened from the editor; closing it reopens the editor. */
    private final Set<UUID> inStation = ConcurrentHashMap.newKeySet();

    ClientBridge(Vaults plugin) { this.plugin = plugin; }

    @Override
    public void onPluginMessageReceived(String channel, Player player, byte[] message) {
        if (!CHANNEL.equals(channel) || !allow(player.getUniqueId())) return;
        final int id;
        final DataInputStream in = new DataInputStream(new ByteArrayInputStream(message));
        try {
            id = in.readUnsignedByte();
            switch (id) {
                case C_HELLO -> {
                    int version = in.available() >= 4 ? in.readInt() : 0;
                    if (version == PROTOCOL_VERSION) modded.add(player.getUniqueId());
                    else modded.remove(player.getUniqueId());
                    onPlayer(player, () -> sendInfo(player, plugin.pageLimit(player.getUniqueId())));
                }
                case C_REQUEST_PAGE -> sendPage(player, in.readInt());
                case C_OPEN_PAGE -> {
                    int page = in.readInt();
                    plugin.runOnPlayer(player, () -> {
                        if (player.isOnline()) plugin.openVault(player, page, player.getUniqueId());
                    });
                }
                case C_EDITOR_OPEN -> onPlayer(player, () -> {
                    VaultEditor old = editors.remove(player.getUniqueId());
                    if (old != null) old.close();
                    VaultEditor ed = new VaultEditor(plugin, this, player);
                    editors.put(player.getUniqueId(), ed);
                    ed.open();
                });
                case C_CLICK -> {
                    VaultEditor.Addr a = readAddr(in);
                    int action = in.readByte(), button = in.readByte();
                    withEditor(player, ed -> ed.click(a, action, button));
                }
                case C_DRAG -> {
                    int button = in.readByte(), count = in.readInt();
                    if (count < 1 || count > MAX_DRAG_SLOTS) return;
                    VaultEditor.Addr[] addrs = new VaultEditor.Addr[count];
                    for (int i = 0; i < count; i++) addrs[i] = readAddr(in);
                    withEditor(player, ed -> ed.drag(button, addrs));
                }
                case C_PANEL_CLOSE -> {
                    int panel = in.readInt();
                    withEditor(player, ed -> ed.closePanelByClient(panel));
                }
                case C_EDITOR_CLOSE -> onPlayer(player, () -> {
                    VaultEditor ed = editors.remove(player.getUniqueId());
                    if (ed != null) ed.close();
                });
                case C_OPEN_STATION -> {
                    int station = in.readUnsignedByte();
                    onPlayer(player, () -> openStation(player, station));
                }
                case C_STONECUTTER_SELECT -> {
                    int index = in.readInt();
                    withEditor(player, ed -> ed.selectRecipe(index));
                }
                default -> { }
            }
        } catch (IOException ignored) {
            // Malformed packet from the client: drop it.
        }
    }

    private static VaultEditor.Addr readAddr(DataInputStream in) throws IOException {
        return new VaultEditor.Addr(in.readByte(), in.readInt(), in.readInt());
    }

    /** Runs on the player's thread, directly when we are already on it (keeps packet order). */
    private void onPlayer(Player player, Runnable r) {
        if (Bukkit.isOwnedByCurrentRegion(player)) r.run();
        else plugin.runOnPlayer(player, () -> { if (player.isOnline()) r.run(); });
    }

    private void withEditor(Player player, java.util.function.Consumer<VaultEditor> op) {
        onPlayer(player, () -> {
            VaultEditor ed = editors.get(player.getUniqueId());
            if (ed != null) op.accept(ed);
        });
    }

    private boolean allow(UUID id) {
        long now = System.currentTimeMillis() / 1000;
        long[] w = rate.computeIfAbsent(id, k -> new long[2]);
        synchronized (w) {
            if (w[0] != now) { w[0] = now; w[1] = 0; }
            return ++w[1] <= MAX_REQUESTS_PER_SECOND;
        }
    }

    // ─── Hooks from Vaults ──────────────────────────────────────────────

    /** /vault for a player with the v2 mod: tell the client to open its editor. False if they don't have it. */
    boolean openEditor(Player player) {
        if (!modded.contains(player.getUniqueId())) return false;
        send(player, out -> out.writeByte(S_OPEN_EDITOR));
        return true;
    }

    /** Opens a vanilla workstation with no block (closing the editor first, which returns the cursor). */
    private void openStation(Player player, int station) {
        if (station < 0 || station >= STATIONS.length || !player.hasPermission("vaults.station." + STATIONS[station])) return;
        VaultEditor ed = editors.remove(player.getUniqueId());
        if (ed != null) ed.close();
        InventoryView view = switch (station) {
            case 0 -> player.openWorkbench(null, true);
            case 1 -> player.openAnvil(null, true);
            case 2 -> player.openStonecutter(null, true);
            case 3 -> player.openSmithingTable(null, true);
            case 4 -> player.openGrindstone(null, true);
            case 5 -> player.openLoom(null, true);
            case 6 -> player.openCartographyTable(null, true);
            default -> player.openInventory(player.getEnderChest());
        };
        if (view != null) inStation.add(player.getUniqueId());
    }

    /** Any inventory closed: if it was a station opened from the editor, reopen the editor next tick. */
    void stationClosed(Player player) {
        if (!inStation.remove(player.getUniqueId())) return;
        plugin.runOnPlayer(player, () -> {
            // Skip if something else opened in the meantime (another plugin's menu, a chest).
            if (player.isOnline() && player.getOpenInventory().getType() == InventoryType.CRAFTING) openEditor(player);
        });
    }

    static int stationMask(Player player) {
        int mask = 0;
        for (int i = 0; i < STATIONS.length; i++)
            if (player.hasPermission("vaults.station." + STATIONS[i])) mask |= 1 << i;
        return mask;
    }

    void onQuit(Player player) {
        UUID id = player.getUniqueId();
        inStation.remove(id);
        modded.remove(id);
        rate.remove(id);
        VaultEditor ed = editors.remove(id);
        if (ed != null) ed.close();
    }

    /** Plugin disable: return every open editor's cursor, grid and stonecutter input. */
    void closeAll() {
        for (UUID id : editors.keySet()) {
            VaultEditor ed = editors.remove(id);
            // Items go back first; the page save/unpin after it may throw while disabled (no scheduling), onDisable flushes pages itself.
            if (ed != null) try { ed.close(); } catch (RuntimeException ex) { plugin.getLogger().fine("Editor close on disable: " + ex); }
        }
    }

    /** Someone changed a page in the chest GUI: resend it to the owner's open editor next tick. */
    void vaultChangedElsewhere(UUID owner, int page) {
        VaultEditor ed = editors.get(owner);
        if (ed != null) ed.scheduleRefresh(page);
    }

    // ─── Sending ────────────────────────────────────────────────────────

    void sendInfo(Player player, int pageCount) {
        int rows = plugin.rows(), stations = stationMask(player);
        send(player, out -> {
            out.writeByte(S_INFO);
            out.writeInt(PROTOCOL_VERSION);
            out.writeInt(pageCount);
            out.writeInt(rows);
            out.writeInt(stations);
        });
    }

    /** v1 REQUEST_PAGE: snapshot now, encode off-thread. */
    private void sendPage(Player player, int page) {
        UUID self = player.getUniqueId();
        if (page < 1 || page > plugin.pageLimit(self)) return;
        int slots = plugin.rows() * 9;
        CompletableFuture<ItemStack[]> contents = plugin.pageContents(self, page);
        contents.thenApplyAsync(items -> encodePage(page, slots, items), plugin.asyncExecutor())
                .thenAccept(bytes -> {
                    if (bytes == null || !fits(player, bytes)) return;
                    plugin.runOnPlayer(player, () -> {
                        if (player.isOnline()) player.sendPluginMessage(plugin, CHANNEL, bytes);
                    });
                })
                .exceptionally(ex -> {
                    plugin.getLogger().warning("Failed to send vault page " + page + " to " + player.getName() + ": " + ex);
                    return null;
                });
    }

    /** Editor path: encode and send right away so it stays ordered with SLOT messages. */
    void sendPageNow(Player player, int page, int slots, ItemStack[] items) {
        byte[] bytes = encodePage(page, slots, items);
        if (bytes != null && fits(player, bytes)) player.sendPluginMessage(plugin, CHANNEL, bytes);
    }

    void sendSlot(Player player, int area, int index, int slot, ItemStack item) {
        send(player, out -> {
            out.writeByte(S_SLOT);
            out.writeByte(area);
            out.writeInt(index);
            out.writeInt(slot);
            writeItem(out, item);
        });
    }

    void sendContainer(Player player, int area, ItemStack[] items) {
        send(player, out -> {
            out.writeByte(S_CONTAINER);
            out.writeByte(area);
            out.writeInt(items.length);
            for (ItemStack it : items) writeItem(out, it);
        });
    }

    void sendStonecutterRecipes(Player player, int selected, java.util.List<ItemStack> results) {
        send(player, out -> {
            out.writeByte(S_STONECUTTER_RECIPES);
            out.writeInt(selected);
            out.writeInt(results.size());
            for (ItemStack it : results) writeItem(out, it);
        });
    }

    void sendPanel(Player player, int panel, int page, int slot, ItemStack[] items) {
        send(player, out -> {
            out.writeByte(S_PANEL);
            out.writeInt(panel);
            out.writeInt(page);
            out.writeInt(slot);
            for (ItemStack it : items) writeItem(out, it);
        });
    }

    void sendPanelClosed(Player player, int panel) {
        send(player, out -> {
            out.writeByte(S_PANEL_CLOSED);
            out.writeInt(panel);
        });
    }

    private static void writeItem(DataOutputStream out, ItemStack it) throws IOException {
        if (it == null || it.isEmpty()) { out.writeInt(-1); return; }
        byte[] blob = it.serializeAsBytes();
        out.writeInt(blob.length);
        out.write(blob);
    }

    private boolean fits(Player player, byte[] bytes) {
        if (bytes.length <= MAX_MESSAGE_BYTES) return true;
        plugin.getLogger().warning("CraftyVaults message for " + player.getName()
                + " is too large to send to the client mod (" + bytes.length + " bytes).");
        return false;
    }

    static byte[] encodePage(int page, int slots, ItemStack[] items) {
        try {
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            int count = 0;
            try (DataOutputStream out = new DataOutputStream(body)) {
                for (int i = 0; i < Math.min(slots, items.length); i++) {
                    ItemStack it = items[i];
                    // Nav slots never hold items (clicks there are cancelled); skip just in case.
                    if (it == null || it.isEmpty() || i == slots - 1 || i == slots - 9) continue;
                    byte[] blob = it.serializeAsBytes();
                    out.writeInt(i);
                    out.writeInt(blob.length);
                    out.write(blob);
                    count++;
                }
            }
            ByteArrayOutputStream msg = new ByteArrayOutputStream(body.size() + 16);
            try (DataOutputStream out = new DataOutputStream(msg)) {
                out.writeByte(S_PAGE);
                out.writeInt(page);
                out.writeInt(slots);
                out.writeInt(count);
                body.writeTo(out);
            }
            return msg.toByteArray();
        } catch (IOException ex) {
            return null; // in-memory streams don't throw
        }
    }

    private interface Writer { void write(DataOutputStream out) throws IOException; }

    private void send(Player player, Writer w) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            w.write(out);
        } catch (IOException ignored) {
            return;
        }
        byte[] b = bytes.toByteArray();
        if (fits(player, b)) player.sendPluginMessage(plugin, CHANNEL, b);
    }
}
