# PackManager

Merges the resource packs of all plugins (and your own) into **one** pack and sends that to the players.
One download, one prompt, your icon and your description.

Paper / Folia 1.21 - 26.x, Java 21+. Download: [latest release](../../releases/tag/latest)

## Setup

1. Put `PackManager-*.jar` into `plugins/` and restart.
2. That's it. `/packs` shows what was merged.

Icon: replace `plugins/PackManager/icon.png`. Description, prompt and everything else: `config.yml`, then `/packs reload`.

## Where packs come from

1. `plugins/PackManager/packs`: your own zips or folders
2. `extra` in `config.yml`: links or paths
3. **Inside plugin jars**: any folder or zip that contains a `pack.mcmeta`. Best way for your own plugins, see [PLUGIN-GUIDE.md](PLUGIN-GUIDE.md)
4. Links to a pack `.zip` in the `config.yml` of a plugin (the link must be public)
5. Packs a plugin sends that weren't found any other way. They are fetched once and merged from then on

## When it merges

- On every server start, after all plugins have loaded
- When something in the `packs` folder (or the icon) changes, within a few seconds
- When a plugin is loaded or unloaded while running, and on `/packs reload`

If nothing changed, the result is byte for byte the same, so players don't download it again.
Players who are online get a new version when they rejoin, or right away with `/packs send all`.

## What happens to the packs the plugins send themselves

They are held back, because their content is already in the merged pack. The plugin is told "loaded" or "declined"
under its own pack id, so it behaves as usual. Players are only ever asked for one pack.

## Same file in two packs

Fonts, sounds, languages, atlases and custom model data of the same item are combined. For anything else the higher
pack wins and the console names the file. Change the order with `priority`.

## Hosting

The pack is offered on the **normal Minecraft port** and on a second port (`hosting.port`, 8164). PackManager tests the address
players join with and the server's IP on both ports, uses what works, and tries the next one if a download fails. The console
shows the results (`Pack address ...: works`). If nothing works, open port 8164 (TCP) in the panel and the firewall, or set
`hosting.public-url`. The merged zip is also at `plugins/PackManager/output/pack.zip`.

## Commands (`packmanager.admin`)

| Command | |
|---|---|
| `/packs` | What is in the merged pack |
| `/packs reload` | Reload the config, check all links, merge again |
| `/packs send [player\|all]` | Send the pack now |

`packmanager.bypass`: not kicked when declining the pack.
