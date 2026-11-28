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
| 4 | CRAFT | ignored (send 0) | `0..8` the 3×3 grid (row-major), `9` the result |
| 5 | STONECUTTER | ignored | `0` input, `1` result |
| 6 | ENDER | ignored | `0..26` the player's own ender chest |

Only the sender's own vault is ever addressed. Areas 4–6 require the matching station
permission (`vaults.station.crafting` / `stonecutter` / `enderchest`, i.e. stationMask bits 0 / 2
/ 7); without it every address in that area is rejected.

### Inline stations (areas 4–6)

- The crafting grid and stonecutter input are per-editor, in server memory. On EDITOR_CLOSE,
  quit, OPEN_STATION or plugin disable their items go back into the player's inventory (dropped
  at the player if it is full), exactly like closing a vanilla crafting table. ENDER is the
  player's real ender chest inventory.
- Grid, stonecutter input and ender slots behave like any other slot for every CLICK action and
  DRAG, with these differences:
  - QUICK_MOVE / MOVE_ONE from CRAFT, STONECUTTER or ENDER go to the player inventory (like a
    vault slot). From PLAYER, the "focus" may now also be ENDER (index 0); CRAFT and STONECUTTER
    are never a focus (vanilla: shift-click from the inventory never fills a crafting grid).
    Clicking any ENDER slot sets the focus to ENDER, exactly as clicking a vault page or panel
    does.
  - Result slots (CRAFT 9, STONECUTTER 1) can never receive items (not by PICKUP, DRAG, SWAP,
    QUICK_MOVE, PULL). On a result slot only these work:
    - PICKUP (either button): if the cursor is empty, or holds the same item with room for the
      whole result, the result goes onto the cursor and one craft is consumed.
    - QUICK_MOVE: crafts repeatedly into the player inventory (vanilla shift-click), stopping when
      the result changes, the inputs run out, or the inventory can't take a whole result; at most
      64 crafts per click.
    - THROW: button 0 or 1 drops one craft's result, consuming one craft. Button 2 (client sends it
      for Ctrl+Shift+Q) crafts like QUICK_MOVE but drops each result at the player instead.
  - Crafting uses the server's vanilla recipe matching (`Bukkit.craftItemResult` with the
    player), so leftovers such as empty buckets stay in the grid.
  - Auto-refill: when a craft empties a grid slot, the server moves up to a full stack of the same item
    (`isSimilar`) into it from the focus container (vault page, panel or ender chest), then any open
    panel, then any vault page, skipping
    vault slots whose shulker is open in a panel. So repeated crafts and QUICK_MOVE keep going
    while the focus container has ingredients.
  - Stonecutter: the available recipes are every stonecutting recipe whose input matches the
    input slot, sorted by result item key. Changing the input to a different item resets the
    selection to none (-1); the selection survives the input count changing. Taking a result
    consumes one input item.
- After every operation the server sends SLOT for each changed grid/input/ender slot and for a
  changed result slot, and STONECUTTER_RECIPES whenever the recipe list or selection changed.

## Client → server

| id | name | fields | effect |
|----|------|--------|--------|
| `0x00` | HELLO | `int protocolVersion` (= 2) | Server answers with INFO and remembers that this player has the mod. Send on join and on channel register. |
| `0x01` | REQUEST_PAGE | `int page` | Server answers with PAGE. Ignored if out of range. |
| `0x02` | OPEN_PAGE | `int page` | (v1, kept) opens the page as a normal chest inventory. |
| `0x03` | EDITOR_OPEN | — | The overview screen opened. Server loads/pins every page (keeps them in memory while the editor is open), then sends INFO followed by one PAGE per page. The client does not need REQUEST_PAGE in v2. |
| `0x04` | CLICK | address, `byte action`, `byte button` | One click. See actions below. |
| `0x05` | DRAG | `byte button` (0 left = split evenly, 1 right = one each), `int count` (1..200), then `count` × address | Mouse drag with an item on the cursor over several slots (vanilla quick-craft). VAULT, PANEL, PLAYER, CRAFT grid, STONECUTTER input and ENDER addresses; invalid ones (and result slots) are skipped. |
| `0x06` | PANEL_CLOSE | `int panel` | Close one shulker panel. |
| `0x07` | EDITOR_CLOSE | — | The overview screen closed. Server puts the cursor item back in the player's inventory (dropping what doesn't fit), closes all panels, unpins and saves pages. |
| `0x08` | OPEN_STATION | `byte station` | Sidebar icon. If the player has `vaults.station.<name>`, the server closes the editor (as EDITOR_CLOSE) and opens that vanilla menu with no block. When that menu closes, the server sends OPEN_EDITOR so the client returns to the editor (skipped if another inventory opened meanwhile). |
| `0x09` | STONECUTTER_SELECT | `int index` | Select recipe `index` of the current STONECUTTER_RECIPES list (`-1` = none). Out-of-range is ignored. The server then sends the new result SLOT and STONECUTTER_RECIPES. |

Stations (index → name): 0 crafting, 1 anvil, 2 stonecutter, 3 smithing, 4 grindstone, 5 loom,
6 cartography, 7 enderchest.

### CLICK actions

| action | name | button | behaviour (vanilla chest rules) |
|--------|------|--------|---------------------------------|
| 0 | PICKUP | 0 left, 1 right | Left: empty cursor picks the stack up; empty slot takes the whole cursor; same item merges up to max stack; different item swaps. Right: empty cursor picks up half (rounded up); empty or same-item slot takes one; different item swaps. OUTSIDE address: drops the cursor (left = all, right = one). |
| 1 | QUICK_MOVE | 0 | Shift-click. From VAULT or PANEL: into the player inventory (merge first, then empty slots; hotbar first, scanning from the end like a chest). From PLAYER: into the "focus" container, which is the vault page or panel the player last clicked in (default vault page 1); merge first, then empty slots. |
| 2 | SWAP | `0..8` hotbar slot, or `40` offhand | Number key / F over a slot: swaps the slot with that hotbar/offhand slot. |
| 3 | THROW | 0 one item, 1 whole stack | Q / Ctrl+Q over a slot: drops from that slot into the world (only when the cursor is empty). |
| 4 | OPEN_SHULKER | 0, or `1..4` target panel + 1 | 0: middle-click a shulker box in a VAULT slot: opens it in the first free panel (0..3). If that shulker is already open, closes its panel instead. If all 4 panels are in use, nothing happens. `1..4`: opens it in panel `button - 1`, closing what that panel showed (PANEL_CLOSED, then PANEL); a shulker already open elsewhere is left alone. Used for restoring panels into their old spot and for auto-replace; if the focus was on that panel, it stays there (the client mirrors this). |
| 7 | CRAFT_SHULKER | 0, or `1..4` target panel + 1 | Address: an empty VAULT slot. Needs `vaults.station.crafting`. Takes 2 shulker shells and 1 chest from anywhere in the owner's vault pages (page and slot order) and puts a plain shulker box in that slot; then, if button > 0, opens it as OPEN_SHULKER with that button. Ignored if the slot isn't empty or the ingredients are missing. |
| 5 | MOVE_ONE | 0 | Item Scroller style: like QUICK_MOVE (same targets and order) but moves only one item. |
| 6 | PULL | 0 one item, 1 fill the stack | Item Scroller style: pulls items matching the (non-empty) addressed slot from its other side (the targets QUICK_MOVE from that slot would use) into it, up to its max stack size. Vault slots whose shulker is open in a panel are never used as a source. |

"Move all matching", "move everything" and shift-drag are client-side loops of QUICK_MOVE; the
server needs nothing extra for them.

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
| `0x00` | INFO | `int protocolVersion`, `int pageCount`, `int rows`, `int stationMask` (bit i set = the player may use station i; older servers omit it, read as 0) |
| `0x01` | PAGE | `int page`, `int slotCount` (rows × 9), `int itemCount`, then `itemCount` × (`int slot`, `int length`, `byte[length] item`) |
| `0x02` | SLOT | `byte area` (0 VAULT / 1 PANEL / 4 CRAFT / 5 STONECUTTER / 6 ENDER), `int index`, `int slot`, `item` | One slot changed. |
| `0x03` | PANEL | `int panel`, `int page`, `int slot` (the vault slot holding the shulker), then 27 × `item` | A panel opened (or was fully refreshed). |
| `0x04` | PANEL_CLOSED | `int panel` |
| `0x05` | OPEN_EDITOR | — | The player ran `/vault` (or `/vault <page>`) and has the mod: the client opens the overview screen (which then sends EDITOR_OPEN). |
| `0x06` | CONTAINER | `byte area` (4 / 5 / 6), `int count`, then `count` × `item` | Full contents of an inline station: CRAFT 10 (grid 0..8, result 9), STONECUTTER 2 (input, result), ENDER 27. Sent right after INFO on EDITOR_OPEN for each permitted station. |
| `0x07` | STONECUTTER_RECIPES | `int selected` (-1 = none), `int count`, then `count` × `item` (each recipe's result, in list order) | The current stonecutter recipe list. Sent after the CONTAINER for STONECUTTER and whenever the list or selection changes. |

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
