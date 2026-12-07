# Vault Hunters 3 Deck Optimiser

A small Forge mod for the Vault Hunters 3rd Edition modpack (Minecraft 1.18.2).
It adds a **Best** button to the Card Binder screen. Pressing it searches for
the best arrangement of your cards in a deck, scored with weights you set per
attribute, and shows the top layouts next to your current one.

- **Client only:** it shows suggestions and nothing else. It sends nothing to
  the server and moves no items. It only knows the binder pages you flip
  through.
- **Client and server:** with the same JAR on the server, the server sends
  every card in the binder when you press **Best**, so there is no need to
  flip pages, and an **Apply** button has the server move the cards into the
  layout you picked.

Scores come from the Vault mod's own deck code, so scaling cards, conditions,
greed cards and deck modifiers count exactly as they do in the game.

This is an unofficial fan project, not affiliated with or endorsed by the Vault
Hunters team. It contains no Vault Hunters code or assets.

## Installing

1. Download the JAR from the
   [latest release](https://github.com/playaz87/vault-hunters-3-deck-optimiser/releases/latest).
2. With the game closed, put it in the pack instance's `mods/` folder.
3. Optional, for **Apply**: put the same JAR in the server's `mods/` folder and
   restart the server. Back up the world first; Apply moves real items.

Client and server check each other's version when a binder opens. Nobody is
refused a connection: if the server has no copy, an older one or a different
one, **Apply** is greyed out and says so (and so does the status icon), and
everything else works as without the server.

If you play on a server you do not run, check that extra client mods are
allowed there.

## Built against

| Thing | Version |
|---|---|
| Minecraft | 1.18.2 |
| Forge | 40.3.11 |
| Vault mod | `the_vault-1.18.2-21.6.1-remastered.6956.jar` |
| Curios (compile only) | `curios-forge-1.18.2-5.0.9.2.jar` |
| Pack | Vault Hunters Third Edition Remastered 3.0.1 |
| Java | 17 |

## Using it

1. Open a Card Binder. Put your deck in its deck slot, or leave the slot empty
   to use the deck you have equipped.
2. If the server has the mod, skip this step: it sends every card in the
   binder when you press **Best**, and the panel restarts with them a moment
   later. Otherwise, flip through the binder's pages: the server only sends
   the page on screen, so the mod knows only the cards on pages you have
   looked at since opening the binder. Cards in your inventory and in the deck
   are always included.
3. Press **Best** (under the deck slot).

The binder screen itself is slid to the bottom-right corner, above the row
where JEI keeps its two buttons. That leaves a column on the left, a strip
above the binder and room to the left of the binder's deck area, where the
new panel is being built. Clicks on it never reach the binder. Everything in
the binder works as before. On a screen too small for this, the binder stays
where the game puts it and none of the below shows.

### Best (the new panel, being built)

The binder's screen is laid out for GUI scale 3. At any other GUI scale, if
the window is big enough, the binder opens at scale 3 and your own scale comes
back the moment it closes (your setting is never changed). When the window is
too small for it (under about 2060 x 980 pixels), the Best button beside the
deck slot is greyed out, and hovering it says how big the window needs to be.

Always on while the binder is open. The **Best** column on the left has a
square for every deck type you have unlocked, in rows by the most sockets a
deck of that type can have (**1 core**, **2 core**, ...; a row only when some
type has that many), each showing what the best layout of a fresh, empty
deck of that type would gain over your deck as it is now: the deck in the
binder's slot, or your equipped deck when the slot is empty.
Under its tabs the column scrolls with the mouse wheel when it is taller
than the window allows (a thin bar on its right edge shows it). A grey `~` number is rough, from a quick pass; it turns green (better) or red
(worse) once that type's full search is done. A blue dot marks your deck's
own type. Hover a square for details.

Click a square to preview that type: its best layout appears beside the
binder's deck area at the same size, gold-edged, with the deck's own text
under it level with the binder's, and the type's name and gain below that.
A small square above the binder's deck slot shows what the preview holds
(gold for a deck type or a core, the Active deck's colour for a layout of it); click it,
or the square or layout again, to hide the preview. The preview's text scrolls with the mouse
wheel, with a scroll bar like the binder's when it runs long. A preview is
only a look: it moves nothing.

**Your decks**: a column under the binder's deck slot with a square for the
deck in the slot (cyan), the deck in your Curio slot (magenta) and the decks
in your inventory (pink, with a count; a list to pick from when there are two
or more). Everything above works on your **Active** deck. Click a square to
make that deck Active; click the Active one again to go back to the slot's
deck. With two or more inventory decks, clicking the Inventory square while
one of them is Active goes back to the slot's deck, and the next click opens
the list. The binder's own slot stays for putting decks in and taking them
out. A picked Curio or inventory deck is drawn over the binder's deck area
and stats box, replacing that view (the slot's own deck is switched off
underneath, on your side only, so none of it shows whatever its shape), and
the line under the stats box names
the Active deck in its colour (click it to go back to the slot's deck too). While the mouse is over
the picked deck the binder underneath shows no tooltips and takes no clicks.
Gains, layouts, the Now column and layout previews all follow the Active
deck and its colour, and so does Apply: it rearranges whichever deck is
Active, in the binder's slot, your Curio slot or your inventory. Each time the
binder opens, it starts on the slot's deck.

Under the deck types, the **gold deck** (the type you picked) shows its
sockets, and **Cores** has a square for each stat core you carry or keep in
the chest by the binder (not Bounty or the other resource cores), one of each
kind, keeping the better roll by the game's own test. Cores here only ever go
into the gold deck, up to its sockets, whatever your own deck holds: click
one to put it in the first socket (replacing what is there), shift-click for
the next empty socket, and click a socket to take its core out. One of each
kind, as in Vault. The gold deck with its cores is searched at once (it goes
first) and shown in the preview and the Preview box. With no deck type
picked, the cores are greyed out. A type whose decks roll their sockets when
crafted (say 1 to 3) is put in the row for the most; a core that picks its
slots at random when socketed says so. A look only: you craft the deck and
socket the cores yourself.

Under each deck type with sockets, in brackets and a lighter green: the gain
with its **best cores** found, by itself. Once the type's own search is done,
every mix of your stat cores (up to its sockets, one of each kind) is scored
on its best layout without cores, a little each tick; the top 5 mixes get a
quick search each (a core can want a different layout), and the best 2 of
those a full one, all after everything else. `(...)` means nothing yet, a
`~` that it is still searching. Hover it for the cores; click it to put that
type, with those cores, in the gold deck. The status (`i`) says how many
mixes were scored, in how long, and how the searches are getting on. Picking
another Active deck keeps what was found; changing weights or caps (Re-run)
starts over.

Your **Active deck's own cores** are in the Active box, by Vault's rules: a
free socket for a core of a new kind, or a better roll of a kind it has
(which replaces it and needs no socket). It says how many sockets are used
and free. With two or more free (or an upgrade that could go with a new
core), it lists the **three best plans** of what to socket, such as
"+ Crimson + Azure", each with the gain of your deck with them in its best
layout over your deck as it is. Hover a plan for the split: your best layout
without new cores, and what the cores add (with the layout they allow).
Every plan is scored on your deck's best layout, the top 5 searched quickly
and the best 2 in full, after everything else. Under the plans, **each
alone**: every core it can take on its own, with its gain. Click a plan or a
core to see it in the preview spot; socket them at an anvil to use them.

At the bottom, between JEI's two corner buttons, two small icons with their
words on hover. **Cards from my other decks** (two cards, lit when on; off by
default): click it to let your deck's own layouts use cards from your other
decks; Apply is greyed out for layouts that need them, since it cannot take
cards out of another deck. Clicking it searches your Active deck (and its
core trials) again at once with its new cards; the deck types keep their
results, since they always use every card. **Status** (`i`): hover
it to see how much of the binder has been read, how many cards were read from
your decks, where cores came from, how far the search has got, and what Apply
did. **All decks (dev)**, at the right, opens the old panel below, for
comparing numbers; Escape comes back.

Previews use every card you have: the whole binder, your inventory and the
cards in all your decks (the binder's slot, your Curio slot, those in your
inventory), whichever slot each deck is in. A card's tooltip says where it
was found. Your own deck's layouts keep to the binder, your inventory and
its own cards, since Apply cannot take cards out of another deck (see
"Cards from my other decks" in the old panel).

Above them, a box over each deck, and the stats over the binder:

Both boxes keep their heading at the top and Apply at the bottom; what is in
between scrolls with the mouse wheel when it does not fit (a thin bar on the
right shows it), a whole row at a time.

- **Preview layouts** (gold), over the preview: the best three layouts of
  the deck type or core picked in Best, with their gains over your Active
  deck as it is. The row you pick (#1 to start) is the one in the preview.
  Previews use every card you have, your other decks' too, so under the rows
  it says how many cards the picked layout takes from your other decks (hover
  for why); your Active deck uses them only with the two-card switch on.
  Its **Apply** is always greyed out: craft that deck, or socket that core,
  yourself, then use Apply in the Active box. Hover it for the reason.
- **Active layouts** (in the Active deck's colour), over the binder's deck
  area: your deck as it is, then up to three better layouts with their gain
  and how many slots change. Click one to see it in the preview spot: its
  cards beside the binder's deck area, every slot that changes outlined, its
  text level with the binder's, and its gain and moves below. Click it again
  to hide it, and the gold deck comes back if one is picked: the box clicked
  last has the preview spot. The binder's own deck area is never drawn on: it
  always shows the deck as it is. **Apply** moves the cards for the layout
  you picked (#1 if none), after a second click to confirm. It works on the
  Active deck (binder slot, Curio or inventory) once its full search is done,
  with the mod on the server; hover it to see why when it is greyed out (its
  tooltip sits to the left, so the button stays readable). What Apply did
  shows in one line above it.
- **Stats**, over the binder: the weights and caps every search uses, saved
  for both panels. `-` / `+` change a weight (Shift for steps of 1); click a
  weight or cap to type it (Enter saves, Esc cancels, an empty cap removes
  it). Automatic caps show grey. A scroll bar shows when the list is longer
  than the strip. **All** lists every stat a card can give; **Active** lists
  every stat you have weighted yourself (even one neither deck has yet, so
  you can always re-weight it) plus any other stat either deck has; a stat
  weighted 0 is left out (Active is the default once you have set a weight).
  Stats that are not numbers, like an ability's level, are left out, here
  and in scoring. Two value columns: your Active deck now and the layout
  Apply would use (its colour), and the picked preview layout (gold).
  Changing a weight or cap lights **Re-run**: nothing searches again until
  you press it.

An empty deck's text shows its sockets.

Best searches your deck first, then a quick pass of every type, then each
type in full. The deck you picked last (the gold deck, else your Active
deck) always goes first: when it needs a thread, searches of
other decks stop and go back in the queue. Picking another Active deck keeps
the deck types' finished results (their cards are every card you have, so
they do not change), and only the new Active deck and its core trials are
searched; unless weights or caps changed since the last run. It waits for the server's
copy of the whole binder, then searches again when the binder's cards
change, or when one of your decks (slot, Curio, inventory) is moved, added or
taken away; never while something is on the cursor, so a deck being carried
is not missed. Decks that were only moved keep the deck types' results.
Decks are told apart by what they are (type, sockets, the card in each slot,
cores), not their item data, which Vault rewrites whenever a deck goes into
the binder's slot. A deck you made Active before, unchanged and in the same
place, keeps its finished search (and its core trials') while the binder is
open, so switching back to it is instant; changing the binder's cards,
weights or caps, or an Apply, forgets them. It uses the weights and caps
shared with the old panel, and searches weighted stats only: required cards and
the Bounty target are left out (they belong to a later resource mode).

### The old panel

**All decks (dev)** opens it (on a screen too small for the layout above, the
**Best** button beside the binder's deck slot does). The panel shows:

- **Buttons** along the top: **Re-run** (search again with changed settings),
  **Deck stats** / **Weights** (switch the right-hand side), **All decks**
  (every deck with its results) and **Close** (or press Escape). Pressing
  **Best** again reads everything afresh.
- **Deck picker**: `<` `>` (or scroll over it) switches which deck is being
  optimized. Your own decks come first: the one in the binder, the one
  equipped, and any in your inventory. Each is followed, in green, by a trial
  of every deck core in your inventory it could take (see
  [Trying a core](#trying-a-core)). After those comes an empty deck of every
  type in the pack's `config/the_vault/card/decks.json`, shown in blue, so you
  can see how your cards would do in a shape you do not own. Previews have no
  cores, and deck types the config marks as unobtainable are left out. So are
  types you have not unlocked: a craftable deck counts once its recipe is
  discovered, and a deck with no recipe (a drop or reward, like Cactus) once
  you own one. Each deck shows its icon.
  Cards sitting in your other decks are left out unless you switch on
  **Cards from my other decks** (under Required cards, when you have more
  than one deck). Apply cannot take cards out of another deck, so a layout
  that uses them has Apply greyed out, and those cards' tooltips say so.
- **Layouts by weighted score**: the current deck and up to five suggestions
  that beat it, with the score gain and how many slots differ. Click one to
  view it. Layouts that score exactly the same as one shown, or as your deck
  (such as its mirror image), are hidden and counted; of equal layouts the one
  needing the fewest moves is shown. If nothing beats your deck, the panel
  says so.
- **Required cards**: cards every suggestion must hold (see
  [Required cards](#required-cards)).
- **The deck grid** for the selected layout. Slots outlined in yellow differ
  from the current deck; a gold corner marks a required card. Hover a card to
  see where it was found; click it to require it (or stop requiring it).
- **Attributes** (the **Weights** view): every attribute your cards can give,
  its weight, its cap, and its total now and in the selected layout. Hover a
  row for the game's own wording. Use `-` / `+` to change a weight (shift-click
  for steps of 1), or click the weight or the cap to type a number (Enter
  saves, Escape cancels), then **Re-run**.
- **Deck stats**: the deck's own tooltip text (stats, card effects, sockets and
  cores) for the current deck beside the selected layout, exactly as the game
  writes it.
- **All decks**: every deck on offer with the best score found, the gain over
  your equipped deck as it is, how many runs of its full search agreed on
  that best score, and how long its searches took. A `~` marks a rough number
  from the quick pass. Click a deck to open it.

## Searching

Every deck is searched in the background, on several threads, while the panel
is open:

1. The deck on screen gets a full search first: one run per thread (at least
   6), each from a different starting layout, all at once. Opening another
   deck moves it to the front.
2. Then a quick pass gives every deck a rough result: one short run each.
3. Then your own decks (binder, equipped, inventory) get full searches.
   Previews and core trials get one when you open them.

Results are kept, so switching back to a searched deck is instant. Changing a
weight, cap or required card marks the results out of date: press **Re-run**
to search everything again. The search uses half the processor threads by
default, about one per real core: two threads sharing a core each run at half
speed, so more threads only make each run slower.

If most runs of a full search end on the same best score ("8/12" under
**Agreed**), longer runs are very unlikely to find better. Scattered runs
mean `iterations` could be raised for that deck.

An empty slot is filled whenever a card can go in for free (for example an
arcane card in an arcane slot that nothing else can use), but a card is never
swapped for another that scores the same.

## Required cards

Some cards score nothing but you still want them in the deck: resource and
task cards, or the resource cards a Bounty core needs. Mark them as required
and every suggestion keeps them, placed where they cost the least score.

- In the panel, click a card in the deck grid. (Alt+click in the binder is
  switched off while Best is a stats-only search.)
- Under **Required cards** in the panel, `-` / `+` set how many copies are
  required.

Marking one card marks every identical copy. Required cards are remembered
until the game closes. Press **Re-run** after changing them.

If a required card cannot go in (for example an arcane card with no free
arcane slot), the panel says how many did not fit. A required card you have
not shown the mod (not in a deck, the binder, or your inventory; without the
mod on the server, only binder pages you looked at count) is listed as not
found.

## Caps

Some stats stop helping past a limit. Give an attribute a **cap** and anything
above it scores nothing, so the search stops stacking it and spends the slots
elsewhere. Click the attribute's cap cell and type the largest total that
still counts, in the same units as the totals beside it. Leave it empty for no
cap. A total over its cap is shown in orange with a `*`.

The six stats the game itself limits (cooldown reduction, block chance,
resistance, durability wear reduction, area of effect and lucky hit chance)
get a cap automatically, shown in grey: the game's limit for you minus what
your gear and curios already give. Your equipped deck's own share is not
counted, since the deck being optimized takes its place. Hover the cap to see
the sums. A cap you type (white) wins; empty it to go back to the automatic
one. The numbers come from the copy of your stats the server sends your game,
so they update when your gear changes and you press **Best** again.

## Trying a core

A deck with a free socket can take a deck core (a `the_vault:deck_socket`
item). Keep the cores you want to compare in your inventory: the deck picker
then offers each one the deck could take as a green trial, such as
"In binder: Starter Deck + Crimson Core". The trial uses the same rule as the
anvil: a free socket, or a better version of a core already in the deck.

If the server has the mod, you can also keep your cores in a chest next to the
binder: any of the 26 blocks touching it, corners and the blocks above and
below included. When you press **Best**, the server looks through those blocks
layer by layer from the bottom and stops at the first storage holding a core;
that storage's cores are tried too, marked "(chest)", and the status line says
which chest they came from. A double chest counts whole. Only one chest is
read, so keep all your cores in one place. Nothing is taken out of it.

Colour and efficiency cores change card values, so the trial's scores show
what the core would really give. A Bounty core's condition ("at least 12
resource cards") becomes a target: every layout keeps that many resource
cards, any mix of them, and the search makes the best of the other slots. The
panel shows it under **Required cards** as "Bounty: 9/12 resource cards", in
green once met. Its **on**/**off** button lets the search ignore the
condition and go for stats instead (then **Re-run**). If you know fewer
resource cards than it needs, every layout keeps all of them.

A trial is a what-if: **Apply** is off for it. Socket the core at an anvil,
press **Best** again, and optimize the deck itself. Cores that pick their slots at random
when socketed (the deck picker's tooltip says so) used one roll for the trial,
so the real deck may differ.

## Applying a layout

Needs the mod on the server too; otherwise **Apply** is greyed out.

Select a suggestion for the Active deck (the binder slot's, your Curio deck or
one in your inventory) and click **Apply #n**, then click again to confirm.
The server then:

1. Checks the binder is still open, the deck has the same shape (a Curio or
   inventory deck: is still there, holding exactly the cards that were read,
   and you are not in a vault, where Vault does not let decks be changed), every card in
   the layout still exists (in the deck, the binder's storage or your
   inventory), each card fits its slot, and the binder has room for the cards
   coming out. If any check fails it changes nothing and says why.
2. Moves everything in one go. Cards leaving the deck go into the binder.

A Curio or inventory deck is changed where it is, the same way Vault's own
deck screen changes it. Apply cannot take cards out of your other decks.
It never puts cores into sockets, so a core trial cannot be applied.
After applying, the panel reads everything again: with the server sending the
binder, at once; otherwise flip through the binder's pages again before the
next run.

## How the score works

Attribute totals come from the Vault mod's own deck code, so scalers,
conditions, greed cards and deck cores behave as in the game. Each total is
cut down to its cap if it has one, divided by the largest value any single one
of your cards gives for that attribute, multiplied by its weight, and summed.
So with all weights at 1, one point is roughly "one best card's worth" of any
attribute.

Cards that give no stat themselves (resource and task cards) score nothing.
Require the ones you want (see [Required cards](#required-cards)); a Bounty
core's resource cards are kept by its target (see
[Trying a core](#trying-a-core)).

Settings are saved in `config/vhdeckoptimizer.json`: `weights`, `caps`,
`defaultWeight`, `iterations` and `restarts` (a full search), `quickIterations`
(the quick pass), `threads` (0 = half the processor threads) and
`aimForBounty` (the Bounty target's on/off) and `useOtherDecks` (cards from
your other decks, off by default). `restarts` 0 means one run per
thread, at least 6.

## Building

Needs a JDK 17.

```
./gradlew build
```

The JAR lands in `build/libs/`. Copy it into the `mods/` folder of the client
(and of the server, for Apply) while the game is closed.

The Vault and Curios JARs are downloaded from CurseForge (through CurseMaven)
for compiling only; `gradle.properties` holds their project and file ids. They
are never part of this repository or of the built mod.

## Releases

GitHub Actions builds and tests every push. Merging a change to the mod into
`main` publishes a release with the JAR attached, one patch version above the
last release. Changes to only the workflows, README or licence do not release.

For a minor or major version, push a tag by hand; later merges count up from it:

```
git tag v1.1.0
git push origin v1.1.0
```

## When the pack updates

Everything that touches the Vault mod is in
`src/main/java/vhdeckopt/vault/VaultAdapter.java`; its header lists what it
relies on. Update `vault_file_id` in `gradle.properties` to the new file's CurseForge id,
rebuild, and fix that one file if it no longer compiles.

## Source layout

- `search/` – the annealing search (with required cards) and the scoring (with
  caps); plain Java, unit tested.
- `vault/VaultAdapter.java` – the only Vault-facing code.
- `client/` – the binder button, the card cache, the required cards and the panel.

## Licence

MIT. See [LICENSE](LICENSE).
