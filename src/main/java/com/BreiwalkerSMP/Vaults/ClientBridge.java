package com.BreiwalkerSMP.Vaults;

import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.messaging.PluginMessageListener;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/** Plugin-message bridge for the CraftyVaults client mod. Wire format: see PROTOCOL.md. */
final class ClientBridge implements PluginMessageListener {

    static final String CHANNEL = "craftyvaults:main";
    static final int PROTOCOL_VERSION = 1;

    private static final int C_HELLO = 0, C_REQUEST_PAGE = 1, C_OPEN_PAGE = 2;
    private static final int S_INFO = 0, S_PAGE = 1;
    private static final int MAX_REQUESTS_PER_SECOND = 60;
    private static final int MAX_MESSAGE_BYTES = 1_000_000;

    private final Vaults plugin;
    /** player -> {window start second, requests in window} */
    private final Map<UUID, long[]> rate = new ConcurrentHashMap<>();

    ClientBridge(Vaults plugin) { this.plugin = plugin; }

    @Override
    public void onPluginMessageReceived(String channel, Player player, byte[] message) {
        if (!CHANNEL.equals(channel) || !allow(player.getUniqueId())) return;
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(message))) {
            int id = in.readUnsignedByte();
            switch (id) {
                case C_HELLO -> sendInfo(player);
                case C_REQUEST_PAGE -> sendPage(player, in.readInt());
                case C_OPEN_PAGE -> {
                    int page = in.readInt();
                    plugin.runOnPlayer(player, () -> {
                        if (player.isOnline()) plugin.openVault(player, page, player.getUniqueId());
                    });
                }
                default -> { }
            }
        } catch (IOException ignored) {
            // Malformed packet from the client: drop it.
        }
    }

    private boolean allow(UUID id) {
        long now = System.currentTimeMillis() / 1000;
        long[] w = rate.computeIfAbsent(id, k -> new long[2]);
        synchronized (w) {
            if (w[0] != now) { w[0] = now; w[1] = 0; }
            return ++w[1] <= MAX_REQUESTS_PER_SECOND;
        }
    }

    private void sendInfo(Player player) {
        int limit = plugin.pageLimit(player.getUniqueId());
        int rows = plugin.rows();
        send(player, out -> {
            out.writeByte(S_INFO);
            out.writeInt(PROTOCOL_VERSION);
            out.writeInt(limit);
            out.writeInt(rows);
        });
    }

    private void sendPage(Player player, int page) {
        UUID self = player.getUniqueId();
        if (page < 1 || page > plugin.pageLimit(self)) return;
        int slots = plugin.rows() * 9;
        CompletableFuture<ItemStack[]> contents = plugin.pageContents(self, page);
        contents.thenApplyAsync(items -> encodePage(page, slots, items), plugin.asyncExecutor())
                .thenAccept(bytes -> {
                    if (bytes == null) return;
                    if (bytes.length > MAX_MESSAGE_BYTES) {
                        plugin.getLogger().warning("Vault page " + page + " of " + player.getName()
                                + " is too large to send to the client mod (" + bytes.length + " bytes).");
                        return;
                    }
                    plugin.runOnPlayer(player, () -> {
                        if (player.isOnline()) player.sendPluginMessage(plugin, CHANNEL, bytes);
                    });
                })
                .exceptionally(ex -> {
                    plugin.getLogger().warning("Failed to send vault page " + page + " to " + player.getName() + ": " + ex);
                    return null;
                });
    }

    private static byte[] encodePage(int page, int slots, ItemStack[] items) {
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
        player.sendPluginMessage(plugin, CHANNEL, bytes.toByteArray());
    }
}
