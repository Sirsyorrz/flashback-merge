# flashback-merge

Merges recordings from several players on the same server into one [Flashback](https://modrinth.com/mod/flashback) replay, so you can spectate anyone who recorded. Takes ReplayMod `.mcpr` files, Flashback `.zip` replays, or both. Minecraft 26.3 only.

## Usage

Needs a JDK 25+.

```
java -Xmx12g MergeReplays.java "<instance>/flashback/replays/merged.zip" <folder or file> <folder or file> ...
```

Add `--split-days` to get one replay per play day.

## Playback

Merged replays need the multipov mod: download `multipov-1.0.0.jar` from [Releases](https://github.com/Sirsyorrz/flashback-merge/releases/latest) and put it in your instance's `mods` folder next to Flashback and Fabric API. Without it Flashback can't play a merged replay.

### Building multipov

Copy your Flashback jar into `multipov/libs/` and run:

```
cd multipov
./gradlew build
```

The jar ends up in `multipov/build/libs/`.
