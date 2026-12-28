# Horse Routes

A NeoForge mod for Minecraft 1.21.1. Ride somewhere on your horse once, and it can take you there again by itself, there
and back. It can also ride you home, ride to a place on your map, or just keep going the way you're facing.

Designed by DuskyTheDolphin, written with AI assistance.

![A rider and horse following a route through a flowering forest](media/ride.jpg)

![A horse riding itself through cherry trees, filmed from behind and then from above](https://raw.githubusercontent.com/DuskyTheDolphin/cinematic-travel-camera/main/media/chase-cut-overhead.gif)

*The horse is riding itself. Filmed with our Cinematic Travel Camera, played at 2x speed. Pictures are from our modpack,
with a shader and other mods adding the trees and lighting.*

## What it does

- **Record a route.** Press **Alt+R** on a saddled horse, ride, and press it again. Give the route a name and it's kept
  with the world. Jumps, swims and bridges are part of it.
- **Follow it, either way.** Within 32 blocks of any point on the route, open the route menu with **Alt+T** and pick
  **To end** or **To start**. The horse looks at the ground ahead as it goes. It jumps what it can clear and goes round
  trees, fences, animals, players and hostile mobs.
- **Trail or Wide.** A Trail route rides your line. A Wide route may take a better way, and it remembers a quicker ride.
  You can undo what it learned, one step at a time, back to your own recording.
- **Go home.** Set Home in the route menu, then press **Alt+H**. It joins your routes together into the shortest way back.
- **Ride to a place.** Home, your respawn point and your Xaero's Minimap waypoints are in the menu. The horse finds its own
  way over land the world has already made.
- **Auto-ride.** Press **Alt+C** and the horse keeps going along your heading. **A** and **D** or the mouse steer it. It
  stops and tells you why at a cliff, a wall, the sea, or land that hasn't loaded.
  With Icy's Better Horses, shift up to a trot first (its gear-up key, **V** unless you changed it).
- **On arrival.** Each route can stop at its end, get you off the horse, or turn round and ride back.
- **Share a route.** Write it on an empty Create Clipboard and hand it over. Nobody sees your routes otherwise.

Press any movement key to take over at once. On a route, let go for two seconds and the horse carries on. During auto-ride,
A and D steer; S or jump turns it off.

## It changes the ground

**Horses wear paths.** Grass and dirt that ridden horses cross on 5 separate rides turns into dirt path. A path nobody rides
for 7 in-game days heals back. Land that another team has claimed with FTB Chunks is left alone.

Don't want that? Set `wear_paths = false` in `config/forgeward_routes-server.toml`. An operator can put
the ground back with `/forgeward_routes wear undo`.

## Keys

| Key | What it does |
|---|---|
| Alt+R | Start or stop recording |
| Alt+T | Route menu |
| Alt+H | Ride home |
| Alt+G | Full speed on a route: gallop wherever the ground allows (needs Icy's Better Horses) |
| Alt+C | Auto-ride on or off |

You can also give each route its own key for each direction, from its **...** page in the menu. All keys can be changed in
Controls under Horse Routes.

## Known limits

- Made and tested for saddled horses. Other mounts haven't been tested.
- Each player can keep 64 routes per world.
- Riding to a place only uses land that has already been generated. It won't go through land nobody has visited.
- If a wall has been built across a route since you recorded it, the horse stops and says so.
- A horse can still spook, and mobs can still hurt you. It isn't safe to walk away from the keyboard.
- Without Icy's Better Horses there are no gaits, so the horse has one speed.

## Install

On the **server and the client**. In singleplayer, just install it. Players without the mod can still join a server that
has it.

- Minecraft 1.21.1
- NeoForge 21.1 or newer (built against 21.1.250)
- **Create** 6.0 or newer (required: its Clipboard carries shared routes)

## Optional: works with

- **Icy's Better Horses** 2.1 or newer: the horse uses its gaits, from walk to gallop, and rides through mobs when its
  charge is ready.
- **Shoulder Surfing Reloaded**: the camera turns with the horse and stays yours to move.
- **Xaero's Minimap**: your waypoints are places to ride to.
- **Distant Horizons**: on the server, its stored land helps plan long rides.
- **FTB Chunks**: other teams' claims never wear into paths.
- **Cinematic Travel Camera**: its automatic director films your rides.

## Compared with Via Equina

Via Equina also rides your horse for you, along the roads of the Via Romana mod. Horse Routes needs no roads and no Via
Romana: you record any line you like. If you already build Via Romana roads and only want to follow those, Via Equina may
suit you better. The two haven't been tested together.

## Config

`config/forgeward_routes-client.toml`, also in Mods > Horse Routes > Config: how wide to pass hostile mobs, whether to stop
when hurt, whether Wide routes take shorter ways, and the auto-ride settings. If you pre-generate your world, set
`pregen_radius` so horses slow down before land that is still being made.

`config/forgeward_routes-server.toml`: the worn paths.

## Building

`build.ps1` compiles with `javac`. The paths it needs are listed at its top. Mod id `forgeward_routes`.

## Bugs and ideas

GitHub issues on this repository. Please include your mod list and the `[forgeward_routes]` lines from the log.

## License

MIT, see [LICENSE](LICENSE).

NOT AN OFFICIAL MINECRAFT PRODUCT. NOT APPROVED BY OR ASSOCIATED WITH MOJANG OR MICROSOFT.
