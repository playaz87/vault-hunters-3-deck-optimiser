# Vault Hunters 3 Deck Optimiser

A Forge mod for the Vault Hunters: 3rd Edition ReMastered modpack (Minecraft 1.18.2). Open a Card Binder and it can display the best arrangement of your cards, unlocked and crafted decks, stat cores, which are all scored with weights you set per stat. With the mod on the server too, one click rearranges the cards into any deck held, and can provide the automatically read binder contents, along with the core chest (upto one core chest is read).

**All scoring is run on the client to avoid any server impact.**

Numbers are calcuated from the Vault mod's own deck code, so scaling cards, conditions,
greed cards and deck cores count exactly as they do in the game.

This is an unofficial fan project, not affiliated with or endorsed by the Vault
Hunters team. It contains no Vault Hunters code or assets.

![The binder with Best, the gold preview deck and its cores](docs/screenshot-overview.png)

![A Curio deck made Active, with one of its better layouts previewed](docs/screenshot-active.png)

![Hovering a core plan for its split](docs/screenshot-hover.png)

## Features

- **Every deck type at a glance.** A square for each deck type you have
  unlocked, in rows by socket count, each showing what its best layout would
  gain over your current decks.
- **Preview any deck** beside the binder at full size, with its text, before
  you craft it.
- **Cores.** The best mix of your stat cores for each deck type, found for
  you; try your own mix in the gold preview deck; and for the deck you use,
  the three best plans of what to socket next, by Vault's own rules.
- **Your decks.** Work on the deck in the binder's slot, your equipt Curio deck or
  multiple decks in your inventory, without moving it.
- **Better layouts of your own deck**, with the gain and the slots that change
  outlined.
- **Apply** (with the mod on the server): the server moves the cards for you,
  in the binder slot, the Curio slot or your inventory, all or nothing.
- **Your weights and caps**, with automatic caps for the six stats the game
  limits.
- **Everything searches in the background**, on several threads, prioritising the decks
  you are looking at.

## Installing

1. Download the JAR from the
   [latest release](https://github.com/playaz87/vault-hunters-3-deck-optimiser/releases/latest).
2. With the game closed, put it in the pack instance's `mods/` folder.
3. Recommended: put the same JAR in the server's `mods/` folder and restart
   the server. Back up the world first; Apply moves real items.

With the mod on the server, it sends every card in the binder at once, reads
the cores in a chest beside the binder, and does **Apply**. Without it, the mod
still shows everything, but only knows the binder pages you flip through, and
Apply is greyed out.

Client and server check each other's version when a binder opens. Nobody is
refused a connection: if the server has no copy, an older one or a different
one, **Apply** is greyed out and says why, and everything else works.

If you play on a server you do not run, check that extra client mods are
allowed there.

### Screen size

The layout is made for **GUI scale 3**. The binder always opens at scale 3
(your own setting comes back when it closes and is never changed), so the
window needs to be at least about **2060 × 980 pixels**. On a smaller window
the **Best** button beside the deck slot is greyed out and says how big the
window needs to be.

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

Open a Card Binder. The binder slides to the bottom-right corner and the
optimiser fills the space around it. Everything in the binder works as before.

### Best (the column on the left)

A square for every deck type you have unlocked, in rows by the most sockets a
deck of that type can have (1 to 3 cores). Each shows what the
best layout of a fresh deck of that type would gain over your Active deck. A
dull `~` number is a rough first pass; it turns green (better) or red (worse)
once the full search is done. A dot marks your Active deck's own type. With no
Active deck, each square shows its best score instead of a gain. Hover for
details; the column scrolls when it is taller than the window.

Click a square to **preview** that type: its best layout appears beside the
binder's deck area, gold-edged, with its text under it. Click again to hide
it. A preview moves nothing.

Under each type with sockets, in brackets and a lighter green, is its gain
with its **best cores**: every mix of your stat cores is tried for you. Click
it to put that type, with those cores, in the gold deck.

**Cores** has a square for each stat core you carry or keep in the chest by
the binder. Click one to put it in the gold deck's first socket, shift-click
for the next empty socket, and click a socket to take its core out.

### Your decks and the Active deck

Under the binder's deck slot, a square for the deck in the slot (cyan), your
Curio deck (magenta) and the decks in your inventory (pink, with a list when
there are two or more). Click one to make it **Active**: it is drawn over the
binder's deck area, and gains, layouts, stats and Apply all follow it. Click
it again to have no Active deck. With two or more inventory decks, the list
marks the Active one: pick another to switch, or the marked one to clear it.

The binder opens with no Active deck, even with a deck in its slot (Vault's
view of that deck stays hidden until you click it). Putting a deck into the
slot makes it Active; taking the Active deck out leaves none.

### The boxes above the decks

- **Preview layouts** (gold): the best three (or five) layouts of the deck type or core
  picked in Best. Previews use every card you have, including those in your
  other decks, and say how many the picked layout takes from them.
- **Active layouts**: your deck as it is, then three (or five) layouts with
  their gain and how many slots change: the better ones first, then the
  closest below yours, so there is always a next best to step to. Click one
  to preview it, with every changed slot outlined.
  - **Your deck's cores**: sockets used and free, the three best plans of
    cores to socket (hover one for how much comes from the layout and how much
    from the cores), and the gain of each core alone. Click one to preview it.
  - **Apply** moves the cards for the picked layout after a second click to
    confirm. Hover it when greyed out to see why.
- **Stats**, over the binder: the weights and caps every search uses. `-` /
  `+` change a weight (Shift for steps of 1); click a weight or cap to type it.
  Automatic caps show grey. Value columns show your Active deck and the
  preview. Changing a weight or cap lights **Re-run**.

### The icons at the bottom

- **Cards from my other decks** (off by default): lets your Active deck's
  layouts use cards from your other decks. Apply is greyed out for layouts
  that need them, since it cannot take cards out of another deck.
- **Status** (`i`): how much of the binder was read, where cores came from,
  how the searches are going, and what Apply did.
- **Layouts listed** (3 or 5): how many the Preview and Active boxes show.
- **All decks (dev)**: the old panel (see below).

## Searching

The deck you picked last goes first; other searches give way to it. Then a
quick pass of every deck type, then each in full, then the core mixes.
Results are kept while the binder is open: switching between your decks is
instant when they have not changed. The search starts again when the binder's
cards or your decks change (never while something is on the cursor), or when
you press **Re-run** after changing weights or caps. It uses half the
processor threads by default.

## Caps

Some stats stop helping past a limit. Give a stat a **cap** and anything above
it scores nothing, so the search spends the slots elsewhere. Leave it empty
for no cap.

The six stats the game itself limits (cooldown reduction, block chance,
resistance, durability wear reduction, area of effect and lucky hit chance)
get a cap automatically, shown in grey: the game's limit minus what your gear
and curios already give. A cap you type wins; empty it to go back to the
automatic one.

## Applying a layout

Needs the mod on the server, at the same version.

The server first checks that the binder is still open, the deck still holds
exactly the cards that were read, every card in the layout still exists (in
the deck, the binder or your inventory) and fits its slot, and the binder has
room for the cards coming out. A Curio or inventory deck cannot be changed in
a vault. If any check fails, nothing moves and it says why. Otherwise
everything moves at once; cards leaving the deck go into the binder.

Apply never crafts decks or sockets cores: do that yourself, then Apply on the
new deck.

## How the score works

Each stat total is cut down to its cap, divided by the largest value any one
of your cards gives for that stat, multiplied by its weight, and summed. With
all weights at 1, one point is roughly "one best card's worth" of any stat.
Stats that are not numbers, like an ability's level, are left out.

Settings are saved in `config/vhdeckoptimizer.json`: `weights`, `caps`,
`defaultWeight`, `iterations` and `restarts` (a full search),
`quickIterations` (the quick pass), `threads` (0 = half the processor
threads), `useOtherDecks`, `layoutRows` (3 or 5), and `aimForBounty` (old
panel only).

## The old panel

**All decks (dev)** opens the panel from earlier versions, kept for comparing
numbers. It also has tools Best does not have yet: required cards (cards every
layout must keep, such as resource cards) and a Bounty core's resource-card
target. It will go once those have a home in Best.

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
`main` publishes a release with the JAR attached. Changes to only the workflows,
README or licence do not release.

The release tag, the JAR and `mod_version` in `gradle.properties` always carry
the same version:

- For a minor or major version, set `mod_version` in the pull request (or ask
  for it in the issue when Claude writes the pull request). The merge is
  released as exactly that version.
- Otherwise the release is one patch version above the last one. Pull requests
  written by Claude raise `mod_version` themselves; for any other merge the
  workflow commits the new `mod_version` to `main` after building.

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
