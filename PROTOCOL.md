# CraftyVaults client protocol (v2)

Lets the CraftyVaults client mod show all of a player's own vault pages in one screen and edit
them directly: vault slots, up to 4 shulker boxes opened from vault slots, the player's
inventory and the cursor. The server is authoritative for every change; the client never
predicts and only renders what the server sends (vault and shulker slots through this
protocol, player inventory and cursor through vanilla's normal inventory sync).

## Transport

- Plugin message channel: `craftyvaults:main` (both directions).
- Each message is the raw payload bytes, encoded with `java.io.DataOutputStream`
  (big-endian `int`). First byte is the packet id.
- The client must have registered the channel (Fabric API does this automatically when a
  play-phase receiver for `craftyvaults:main` is registered). The server only talks to clients
  that registered it.
- Server → client messages must stay under 1 MiB. A page larger than that is not sent.
- `item` everywhere is `int length` then `byte[length]` of Paper's `ItemStack#serializeAsBytes()`
  (gzip-compressed NBT, vanilla `ItemStack` codec + an int `DataVersion` tag). `length = -1`
  means an empty slot. Client decodes with `NbtIo.readCompressed` (bounded `NbtAccounter`) then
  `ItemStack.CODEC.parse(registryAccess.createSerializationContext(NbtOps.INSTANCE), tag)`.

## Slot addresses

A slot address is `byte area`, `int index`, `int slot`:

| area | name | index | slot |
|------|------|-------|------|
| 0 | VAULT | page, 1-based, `1..pageCount` | `0..rows*9-1`, except the two nav slots `rows*9-9` and `rows*9-1` (always rejected) |
| 1 | PANEL | open shulker panel `0..3` | `0..26` |
| 2 | PLAYER | ignored (send 0) | Bukkit `PlayerInventory` index: hotbar `0..8`, main `9..35` |
| 3 | OUTSIDE | ignored | ignored (click outside every panel) |

Only the sender's own vault is ever addressed.

## Client → server

| id | name | fields | effect |
|----|------|--------|--------|
| `0x00` | HELLO | `int protocolVersion` (= 2) | Server answers with INFO and remembers that this player has the mod. Send on join and on channel register. |
| `0x01` | REQUEST_PAGE | `int page` | Server answers with PAGE. Ignored if out of range. |
| `0x02` | OPEN_PAGE | `int page` | (v1, kept) opens the page as a normal chest inventory. |
| `0x03` | EDITOR_OPEN | — | The overview screen opened. Server loads/pins every page (keeps them in memory while the editor is open), then sends INFO followed by one PAGE per page. The client does not need REQUEST_PAGE in v2. |
| `0x04` | CLICK | address, `byte action`, `byte button` | One click. See actions below. |
| `0x05` | DRAG | `byte button` (0 left = split evenly, 1 right = one each), `int count` (1..200), then `count` × address | Mouse drag with an item on the cursor over several slots (vanilla quick-craft). Only VAULT, PANEL and PLAYER addresses; invalid ones are skipped. |
| `0x06` | PANEL_CLOSE | `int panel` | Close one shulker panel. |
| `0x07` | EDITOR_CLOSE | — | The overview screen closed. Server puts the cursor item back in the player's inventory (dropping what doesn't fit), closes all panels, unpins and saves pages. |

### CLICK actions

| action | name | button | behaviour (vanilla chest rules) |
|--------|------|--------|---------------------------------|
| 0 | PICKUP | 0 left, 1 right | Left: empty cursor picks the stack up; empty slot takes the whole cursor; same item merges up to max stack; different item swaps. Right: empty cursor picks up half (rounded up); empty or same-item slot takes one; different item swaps. OUTSIDE address: drops the cursor (left = all, right = one). |
| 1 | QUICK_MOVE | 0 | Shift-click. From VAULT or PANEL: into the player inventory (merge first, then empty slots; hotbar first, scanning from the end like a chest). From PLAYER: into the "focus" container, which is the vault page or panel the player last clicked in (default vault page 1); merge first, then empty slots. |
| 2 | SWAP | `0..8` hotbar slot, or `40` offhand | Number key / F over a slot: swaps the slot with that hotbar/offhand slot. |
| 3 | THROW | 0 one item, 1 whole stack | Q / Ctrl+Q over a slot: drops from that slot into the world (only when the cursor is empty). |
| 4 | OPEN_SHULKER | 0 | Middle-click a shulker box in a VAULT slot: opens it in the first free panel (0..3). If that shulker is already open, closes its panel instead. If all 4 panels are in use, nothing happens. |

Rules the server enforces on every change:

- A shulker box can't be placed in a PANEL slot (vanilla rule).
- A panel is tied to its vault slot. Before every panel operation the server checks that the
  vault slot still holds a shulker box; if it doesn't (moved, swapped, picked up), the panel is
  closed (PANEL_CLOSED). Picking up or moving the shulker that a panel shows closes that panel
  first.
- Panel edits are written straight back into the shulker item's container contents in the vault
  slot, then the vault page is saved.
- Nav slots, out-of-range pages, and pages above the player's limit are ignored.

The server rate-limits requests (about 200 per second per player); excess requests are dropped.

## Server → client

| id | name | fields |
|----|------|--------|
| `0x00` | INFO | `int protocolVersion`, `int pageCount`, `int rows` |
| `0x01` | PAGE | `int page`, `int slotCount` (rows × 9), `int itemCount`, then `itemCount` × (`int slot`, `int length`, `byte[length] item`) |
| `0x02` | SLOT | `byte area` (0 VAULT / 1 PANEL), `int index`, `int slot`, `item` | One vault or panel slot changed. |
| `0x03` | PANEL | `int panel`, `int page`, `int slot` (the vault slot holding the shulker), then 27 × `item` | A panel opened (or was fully refreshed). |
| `0x04` | PANEL_CLOSED | `int panel` |
| `0x05` | OPEN_EDITOR | — | The player ran `/vault` (or `/vault <page>`) and has the mod: the client opens the overview screen (which then sends EDITOR_OPEN). |

- Empty slots are omitted from PAGE. The two navigation slots are never sent as items.
- While the editor is open the server may send PAGE (and PANEL for panels on that page) at any
  time, e.g. when a guest or admin changed the page in the normal chest GUI. The client replaces
  that page's contents. PANEL_CLOSED is also sent in reply to the client's PANEL_CLOSE.
- Editor requests are ignored while the player has another container open on the server, and a
  shulker stack with more than one item can't be opened in a panel.
- Player inventory and cursor changes reach the client through vanilla's inventory sync (the
  server edits them while the player's own inventory menu is the open menu).
- If the client's `protocolVersion` differs from the server's, the server still sends INFO with
  its own version; the client should disable itself on mismatch.
