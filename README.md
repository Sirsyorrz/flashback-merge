# flashback-merge

Merges recordings from several players on the same server into one [Flashback](https://modrinth.com/mod/flashback) replay, so you can spectate anyone who recorded. Takes ReplayMod `.mcpr` files, Flashback `.zip` replays, or both. Minecraft 26.3 only.

## Usage

Needs a JDK 25+.

```
java -Xmx12g MergeReplays.java "<instance>/flashback/replays/merged.zip" <folder or file> <folder or file> ...
```

Add `--split-days` to get one replay per play day.

## Playback

Merged replays need the multipov mod next to Flashback. To build it, copy your Flashback jar into `multipov/libs/` and run:

```
cd multipov
./gradlew build
```

The jar ends up in `multipov/build/libs/`.
