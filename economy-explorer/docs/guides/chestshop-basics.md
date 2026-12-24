---
title: Selling with ChestShops
order: 5
description: Build a chest shop with a sign so other players can buy from or sell to you automatically — even while you're offline.
---

# Selling with ChestShops

A **ChestShop** is a chest with a sign on it that buys or sells items automatically.
Once it's set up, other players trade with it on their own — you get paid (or stocked)
even when you're offline.

## What you need

- A **container** — a chest (or a double chest, barrel, etc.).
- The items you want to sell, placed inside it.
- A **sign**, placed against the container.

## The four sign lines

A shop sign has exactly four lines, and the order matters:

```text
Steve          ← line 1: your name (the shop owner)
64             ← line 2: how many items per trade
100 : 90       ← line 3: the price — buy and/or sell
DIAMOND        ← line 4: the item
```

| Line | What goes here |
|---|---|
| **1 — Owner** | Your name. Leave it blank and it fills in automatically. |
| **2 — Quantity** | How many items change hands per trade (e.g. `64` for a stack). |
| **3 — Price** | What the shop charges and/or pays (see below). |
| **4 — Item** | The item's name, e.g. `DIAMOND`. Use `?` to fill it in from the first item in the chest. |

> [!NOTE]
> Put the sign on the chest **before** you finish the last line — when you complete a
> valid sign on a container you own, it becomes a shop.

## Setting the price (line 3)

The `B` (buy) and `S` (sell) letters set the prices, **from the customer's point of view**:

| You write | What it means |
|---|---|
| `B 100` | Players **buy** from you for 100 (your shop **sells** to them) |
| `S 90` | Players **sell** to you for 90 (your shop **buys** from them) |
| `100 : 90` | Both — the **first** number is the buy price (100), the **second** is the sell price (90) |

A plain number with no letter (like `100`) makes a **buy-only** shop. The letter can go
before or after the number. Note that the sell price can't be set higher than the buy
price.

> [!NOTE]
> Free shops are disabled in the shipped configuration (`ALLOW_FREE_SHOPS: false`),
> so `0` or `free` prices are normally rejected. Staff can configure this per server.

You can shorten big numbers with `K` and `M` — `1.5K` is 1,500 and `2M` is 2,000,000.

> [!TIP]
> A shop that both buys and sells needs enough **items** in the chest to sell, and
> enough **money** in your balance to buy. Top up whichever side is running low.

## Partial trades

Your shop doesn't refuse a trade just because it can't cover the *whole* amount — it
serves **as much as it can** and charges (or pays) only for that much:

- A customer tries to **buy** a 64-stack but the chest has only 12 left → they get **12**,
  and pay for 12.
- A customer wants to buy 64 but only has enough money for **20** → they get **20**.
- Someone tries to **sell** you 64 but the chest has room for only **30** → you take
  **30** and pay for 30.

A side stops completely only when it hits **zero** — nothing left to sell, no room or
money to buy, or the customer can't afford even a single item.

## Shopping at someone's shop

To trade at a shop, click its sign:

- **Right-click** to **buy** from the shop.
- **Left-click** to **sell** to it.

The trade happens as soon as you click. There is no confirmation step, so check the
quantity and price on the sign first. To see an item's enchantments, lore, and other
details before you buy, look at the sign and run [`/shopinfo`](#check-a-shop).

Goods change hands once the payment has settled, so a buyer's items arrive a moment
after the click. If the payment is refused, nothing is exchanged and a seller gets
their items back. If a buyer's inventory has filled up in the meantime, the items
that do not fit are dropped at their feet, and they are told so. A trade whose
payment cannot be confirmed is put under review: staff settle it from the record.

The [partial-trade](#partial-trades) rule works in your favour as a shopper too: if you
can't afford a full stack, you'll still get as many as your money covers.

A shop whose item line ends in `*` works differently: clicking it opens a menu where
you choose a variation and confirm the trade. See
[Sell several variations with one sign](#sell-several-variations-with-one-sign).

## Sell several variations with one sign

Use a literal prefix followed by `*` on the item line, for example `carlton_dry*`.
It matches item codes beginning with that prefix, ignoring case. For Nexo items,
matching uses the custom item ID rather than a display alias. Only one trailing
`*` is supported; `*` alone is not accepted.

Place at least one matching item in the connected container before creating the
sign. Keep sample items in the container for unlimited admin shops too. The sign's
quantity and price apply to whichever variation the customer chooses.

Buying opens a menu of matching variations currently in the chest. Selling opens
matching variations in the customer's inventory. Select one to open a preview of
the trade. Hover over the items to inspect their name, lore, and other details,
then confirm the displayed quantity and price. Close the menu or choose **Cancel**
to leave without trading. Different names, lore, and other metadata remain
separate choices; a trade never automatically substitutes another variation.

In the preview, choose **Change quantity** to trade **1×, 2×, 4×, or 8×** the
sign quantity, or enter a custom item count. For example, a sign offering 2 items
for $10 lets you choose 3 items for $15. Available shortcuts respect the server's
maximum trade quantity. The refreshed preview shows the actual quantity and total
price after stock, balance, and inventory limits; confirm it to complete the trade.
This works for both buying and selling the selected variation.

If stock, price, quantity, or access changes before you confirm, the trade may be
rejected. Click the sign again to review a fresh offer.

The stock counter totals all matching variations. Wildcard shops are currently
excluded from `/find` and market shop listings, which represent one exact item per
shop; completed sales still appear in transaction history.

## Check a shop

Look at any shop sign and run:

```text
/shopinfo
```

It tells you who owns it, the item, the quantity, and the prices. Not sure what an item
is called for line 4? Hold it and run:

```text
/iteminfo
```

## Selling custom items

Custom items from the server's item plugin (**Nexo**) trade just like vanilla ones — you
don't need to do anything special. The easiest way is to let the sign fill the item in
for you:

1. **Put the custom item** you want to sell **in the chest**.
2. Build the sign as usual, and put `?` on **line 4** (the item line).

The `?` reads the first item it finds in the chest, so the correct name lands on the sign
automatically. If the chest is empty, the sign keeps the `?` and asks you to click it with
the item: hold the item and click the sign to fill it in.
If you'd rather type it, hold the item and run `/iteminfo` — it prints the exact name to
put on line 4 (custom items show a short id or nickname, e.g. `ruby_gem`, rather than a
vanilla material name).

```text
Steve
16
B 500
ruby_gem       ← a custom item's id, or just use ? with the item in the chest
```

> [!NOTE]
> Everything else is identical — quantity, buy/sell prices, [partial trades](#partial-trades)
> and firm ownership all work the same for custom items. Stock the chest with the real
> custom item (not a plain lookalike); the shop only trades exact matches.

## Selling potions and enchanted books

Potions and enchanted books get a short, readable name on the sign. Put one in the chest
and put `?` on **line 4**, and the sign fills in a name like these:

```text
Bk Sharpness V     ← an enchanted book with Sharpness V
Bk Mending         ← an enchantment with only one level has no numeral
Pot Swiftness      ← a drinkable potion
Spl Healing II     ← a splash potion, stronger version
Lin Regen Ext      ← a lingering potion, longer-lasting version
Arr Poison         ← a tipped arrow
```

You can also type the name yourself; capital letters don't matter. `/iteminfo` shows the
name for whatever you're holding, and the
[ChestShop reference](/docs/reference/chestshop#potions-and-enchanted-books) lists every
name.

> [!NOTE]
> Only plain items get a short name. A book with **more than one enchantment**, a renamed
> or custom-brewed potion, or a book you **combined on an anvil** shows a code such as
> `Enchanted Book#Eg` instead, and trades as a separate item from the plain one. Use `?`
> for those.

## Want the shop to pay your company?

A shop normally pays the player who built it. To send the money to a **firm account**
instead, see **[ChestShops for your firm](/docs/guides/chestshop-business)**.

## Where to go next

- Route sales to a business: **[ChestShops for your firm](/docs/guides/chestshop-business)**.
- Every ChestShop command and the full sign format: the **[ChestShop reference](/docs/reference/chestshop)**.

The `/find` results dialog shows each shop's item preview above the selection
buttons, including stored names, enchantments and other item details. Older or
incomplete shop records fall back to the basic material icon; an unreadable icon
does not prevent selecting the shop. Searches remain scoped to your current world.

SELL offers are hidden from `/find` when the paying account cannot afford the
advertised batch. A shop offering both BUY and SELL still appears as BUY if it
cannot afford SELL. Admin shops without a server economy account have unlimited
funds; those with one use that account’s balance. A new search checks funds again.
