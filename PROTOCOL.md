# CraftyVaults client protocol (v1)

Lets a client mod read a player's own vault pages so it can show many at once.

## Transport

- Plugin message channel: `craftyvaults:main` (both directions).
- Each message is the raw payload bytes, encoded with `java.io.DataOutputStream`
  (big-endian `int`). First byte is the packet id.
- The client must have registered the channel (Fabric API does this automatically when a
  play-phase receiver for `craftyvaults:main` is registered). The server only talks to clients
  that registered it.
- Server → client messages must stay under 1 MiB. A page larger than that is not sent.

## Client → server

| id | name | fields | effect |
|----|------|--------|--------|
| `0x00` | HELLO | `int protocolVersion` (= 1) | Server answers with INFO. Send on join and every time the overview opens (page count can change when permissions change). |
| `0x01` | REQUEST_PAGE | `int page` (1-based) | Server answers with PAGE for the sender's own vault. Ignored if out of range. |
| `0x02` | OPEN_PAGE | `int page` (1-based) | Server opens that page of the sender's own vault as a normal chest inventory (same as `/vault <page>`). |

The server rate-limits requests (about 60 per second per player); excess requests are dropped.

## Server → client

| id | name | fields |
|----|------|--------|
| `0x00` | INFO | `int protocolVersion`, `int pageCount`, `int rows` |
| `0x01` | PAGE | `int page`, `int slotCount` (rows × 9), `int itemCount`, then `itemCount` × (`int slot`, `int length`, `byte[length] item`) |

- `item` is Paper's `ItemStack#serializeAsBytes()`: a **gzip-compressed NBT compound** of the
  item stack in the vanilla `ItemStack` codec format, plus an extra int tag `DataVersion`.
  Client side (same game version) decodes it with
  `NbtIo.readCompressed(in, NbtAccounter.unlimitedHeap())` then
  `ItemStack.CODEC.parse(registryAccess.createSerializationContext(NbtOps.INSTANCE), tag)`.
  The extra `DataVersion` key is ignored by the codec.
- Empty slots are omitted. The two navigation slots (`slotCount-9` and `slotCount-1`) are
  never sent as items; the plugin reserves them for its prev/next buttons.
- If the client's `protocolVersion` differs from the server's, the server still sends INFO with
  its own version; the client should disable itself on mismatch.
