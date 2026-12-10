import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Merges ReplayMod recordings from several players on the same server into one Flashback replay.
 * Every dimension stays populated at once; switching between them needs the multipov Flashback add-on,
 * which understands the {@code multipov:action/set_level} action written here.
 */
public final class MergeReplays extends Protocol {
    static final String A_SET_LEVEL = "multipov:action/set_level";
    static final String MOD_ID = "multipov";
    static final String MOD_VERSION = "1.0.0";
    static final List<String> MERGED_ACTIONS = List.of(A_NEXT_TICK, A_GAME, A_CONFIG, A_MOVE, A_CHUNK, A_SET_LEVEL);

    static final long DEFAULT_GAP_MS = 60_000;
    static final long COMPRESSED_GAP_MS = 3_000;
    static final long DEDUPE_WINDOW_MS = 5_000;
    static final int MAX_LIGHT_UPDATES_PER_CHUNK = 16;
    // Shorter than Flashback's own 5 minutes: merged recordings are denser, so replaying up to a seek target costs more.
    static final int SEGMENT_TICKS = 2 * 60 * 20;
    static final int CACHE_WINDOW_SEGMENTS = 6;
    static final long INTERPOLATION_DELAY_MS = 150;
    static final long MAX_SAMPLE_GAP_MS = 150;
    static final double SNAP_DISTANCE = 8;

    // Packets every connected client receives identically; taken from one source only.
    static final Set<Integer> GLOBAL = Set.of(P_BOSS_EVENT, P_CHANGE_DIFFICULTY, P_INITIALIZE_BORDER, P_PLAYER_INFO_REMOVE,
            P_PLAYER_INFO_UPDATE, P_RESET_SCORE, P_RESOURCE_PACK_POP, P_RESOURCE_PACK_PUSH, P_SERVER_DATA,
            P_SET_BORDER_CENTER, P_SET_BORDER_LERP_SIZE, P_SET_BORDER_SIZE, P_SET_BORDER_WARNING_DELAY,
            P_SET_BORDER_WARNING_DISTANCE, P_SET_DEFAULT_SPAWN_POSITION, P_SET_DISPLAY_OBJECTIVE, P_SET_OBJECTIVE,
            P_SET_PLAYER_TEAM, P_SET_SCORE, P_SET_TIME, P_TAB_LIST, P_UPDATE_TAGS);

    static final int P_ANIMATE = 2, P_BLOCK_DESTRUCTION = 5, P_BLOCK_EVENT = 7, P_CHUNKS_BIOMES = 13,
            P_DAMAGE_EVENT = 25, P_DISGUISED_CHAT = 33, P_ENTITY_EVENT = 34, P_EXPLODE = 36,
            P_ADD_TRANSIENT_BLOCK = 37, P_HURT_ANIMATION = 43, P_LEVEL_EVENT = 47, P_LEVEL_PARTICLES = 48,
            P_SET_ENTITY_MOTION = 103, P_SOUND_ENTITY = 118, P_SOUND = 119, P_SWING_ANIMATION = 123,
            P_TAKE_ITEM_ENTITY = 127, P_PROJECTILE_POWER = 138;

    // Identical-content events that every nearby client gets; deduplicated by content within a window.
    static final Set<Integer> DEDUPED_EVENTS = Set.of(P_BLOCK_DESTRUCTION, P_BLOCK_EVENT, P_CHUNKS_BIOMES, P_EXPLODE,
            P_ADD_TRANSIENT_BLOCK, P_LEVEL_EVENT, P_LEVEL_PARTICLES, P_SOUND, P_MAP_ITEM_DATA);
    static final Set<Integer> DEDUPED_CHAT = Set.of(P_SYSTEM_CHAT, P_PLAYER_CHAT, P_DISGUISED_CHAT);

    static final long DEFAULT_DAY_GAP_MS = 4 * 3_600_000L;
    static final DateTimeFormatter DAY_NAME = DateTimeFormatter.ofPattern("EEE d MMM").withZone(ZoneId.systemDefault());
    static final DateTimeFormatter MARKER_TIME = DateTimeFormatter.ofPattern("EEE d MMM HH:mm").withZone(ZoneId.systemDefault());

    public static void main(String[] args) throws Exception {
        long gapMs = DEFAULT_GAP_MS;
        long splitGapMs = 0;
        Path output = null;
        List<Path> inputs = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals("--gap-seconds")) {
                gapMs = Long.parseLong(args[++i]) * 1000;
            } else if (args[i].equals("--split-days")) {
                splitGapMs = DEFAULT_DAY_GAP_MS;
            } else if (args[i].equals("--split-gap-hours")) {
                splitGapMs = (long) (Double.parseDouble(args[++i]) * 3.6e6);
            } else if (output == null) {
                output = Path.of(args[i]);
            } else {
                Path p = Path.of(args[i]);
                if (Files.isDirectory(p)) {
                    try (var files = Files.list(p)) {
                        files.filter(f -> f.toString().endsWith(".mcpr") || f.toString().endsWith(".zip")).sorted().forEach(inputs::add);
                    }
                } else {
                    inputs.add(p);
                }
            }
        }
        if (output == null || inputs.isEmpty()) {
            System.err.println("usage: java MergeReplays.java [--gap-seconds N] [--split-days | --split-gap-hours H] <output.zip> <replay.mcpr|flashback.zip|dir>...");
            System.exit(2);
        }
        if (Files.isDirectory(output)) output = output.resolve("merged.zip");
        Path outputPath = output.toAbsolutePath().normalize();
        inputs.removeIf(p -> p.toAbsolutePath().normalize().equals(outputPath));

        long start = System.nanoTime();
        List<FileInfo> files = scanAll(inputs);
        files = selectFiles(files);
        if (files.isEmpty()) throw new IOException("no usable multiplayer recordings");
        alignClocks(files);

        List<List<FileInfo>> days = splitGapMs > 0 ? splitIntoDays(files, splitGapMs) : List.of(files);
        String base = output.getFileName().toString().replaceFirst("\\.zip$", "");
        for (int d = 0; d < days.size(); d++) {
            List<FileInfo> day = days.get(d);
            Path dayOutput = days.size() == 1 ? output : output.resolveSibling(base + " day " + (d + 1) + " ("
                    + DAY_NAME.format(Instant.ofEpochMilli(day.getFirst().start())) + ").zip");
            Timeline timeline = new Timeline(day, gapMs);
            System.out.printf("%s: %d files, %d sessions, %.1f h of recording%n", dayOutput.getFileName(), day.size(),
                    timeline.starts.length, timeline.totalMs / 3.6e6);
            new Merger(day, timeline, dayOutput).run();
        }
        System.out.printf("done in %.1f min%n", (System.nanoTime() - start) / 6e10);
    }

    /** Groups recordings into play days, cutting wherever nobody recorded for at least {@code gapMs}. */
    static List<List<FileInfo>> splitIntoDays(List<FileInfo> files, long gapMs) {
        List<FileInfo> sorted = new ArrayList<>(files);
        sorted.sort(Comparator.comparingLong(FileInfo::start));
        List<List<FileInfo>> days = new ArrayList<>();
        long dayEnd = Long.MIN_VALUE;
        for (FileInfo f : sorted) {
            if (days.isEmpty() || f.start() - dayEnd >= gapMs) days.add(new ArrayList<>());
            days.getLast().add(f);
            dayEnd = Math.max(dayEnd, f.end());
        }
        return days;
    }

    static final class FileInfo {
        final Path path;
        String metadata;
        boolean singleplayer;
        int protocol;
        String server;
        final Set<Long> seeds = new LinkedHashSet<>();
        long date, durationMs;
        int selfId = Integer.MIN_VALUE;
        UUID selfUuid;
        String selfName;
        long[] gameTimes = new long[0], times = new long[0];
        long correction;
        byte[] icon;

        FileInfo(Path path) { this.path = path; }

        long start() { return date + correction; }
        long end() { return date + correction + durationMs; }
        String label() { return path.getFileName() + " (" + (selfName != null ? selfName : selfUuid) + ")"; }
    }

    static List<FileInfo> scanAll(List<Path> inputs) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(inputs.size(), Math.max(2, Runtime.getRuntime().availableProcessors() / 2)));
        try {
            List<Future<FileInfo>> futures = new ArrayList<>();
            for (Path p : inputs) futures.add(pool.submit(() -> scan(p)));
            List<FileInfo> result = new ArrayList<>();
            for (int i = 0; i < futures.size(); i++) {
                try {
                    result.add(futures.get(i).get());
                } catch (Exception e) {
                    System.err.println("skipping " + inputs.get(i) + ": " + e.getCause());
                }
            }
            return result;
        } finally {
            pool.shutdown();
        }
    }

    static FileInfo scan(Path path) throws IOException {
        FileInfo info = new FileInfo(path);
        try (PacketStream stream = PacketStream.open(path, null)) {
            info.metadata = stream.metadata;
            info.icon = stream.icon;
            info.singleplayer = stream.singleplayer;
            info.protocol = stream.protocol;
            info.server = stream.server;
            info.date = stream.date;
            info.durationMs = stream.durationMs;
            if (info.singleplayer || info.protocol != PROTOCOL) return info;

            HashMap<UUID, String> names = new HashMap<>();
            LongList gameTimes = new LongList(), times = new LongList();
            Phase phase = Phase.LOGIN;
            long lastTs = 0;
            while (stream.next()) {
                long ts = stream.time;
                byte[] packet = stream.packet;
                lastTs = ts;
                Reader r = new Reader(packet);
                int id = r.varInt();
                switch (phase) {
                    case LOGIN -> { if (id == L_LOGIN_FINISHED) phase = Phase.CONFIGURATION; }
                    case CONFIGURATION -> { if (id == C_FINISH) phase = Phase.PLAY; }
                    case PLAY -> {
                        try {
                            if (id == P_START_CONFIGURATION) {
                                phase = Phase.CONFIGURATION;
                            } else if (id == P_LOGIN) {
                                int self = r.int32();
                                info.selfId = self < 0 ? ~self : self;
                                r.bool();
                                int levels = r.varInt();
                                for (int i = 0; i < levels; i++) r.string();
                                r.varInt(); r.varInt(); r.varInt();
                                r.bool(); r.bool(); r.bool();
                                r.varInt();
                                r.string();
                                info.seeds.add(r.int64());
                            } else if (id == P_ADD_ENTITY && info.selfUuid == null) {
                                if (r.varInt() == info.selfId) info.selfUuid = new UUID(r.int64(), r.int64());
                            } else if (id == P_SET_TIME) {
                                gameTimes.add(r.int64());
                                times.add(ts);
                            } else if (id == P_PLAYER_INFO_UPDATE) {
                                readProfileNames(r, names);
                            }
                        } catch (RuntimeException ignored) {
                        }
                    }
                }
            }
            info.durationMs = Math.max(info.durationMs, lastTs);
            info.gameTimes = gameTimes.toArray();
            info.times = times.toArray();
            if (info.selfUuid != null) info.selfName = names.get(info.selfUuid);
        }
        return info;
    }

    static List<FileInfo> selectFiles(List<FileInfo> scanned) {
        // Worlds are told apart by the hashed seed in the login packet: ReplayMod stores the server address and
        // Flashback the server list name, so neither can be compared across the two.
        HashMap<Long, Long> timePerWorld = new HashMap<>();
        for (FileInfo f : scanned) {
            if (f.singleplayer) { System.out.println("skipping singleplayer " + f.path.getFileName()); continue; }
            if (f.protocol != PROTOCOL) { System.out.println("skipping " + f.path.getFileName() + ": protocol " + f.protocol); continue; }
            if (f.selfUuid == null) { System.out.println("skipping " + f.path.getFileName() + ": recording player never spawned"); continue; }
            for (long seed : f.seeds) timePerWorld.merge(seed, f.durationMs, Long::sum);
        }
        Long world = timePerWorld.entrySet().stream().max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse(null);
        List<FileInfo> chosen = new ArrayList<>();
        for (FileInfo f : scanned) {
            if (f.singleplayer || f.protocol != PROTOCOL || f.selfUuid == null) continue;
            if (!f.seeds.contains(world)) {
                System.out.println("skipping " + f.path.getFileName() + ": different world (" + f.server + ")");
                continue;
            }
            chosen.add(f);
        }
        // The same player can't record twice at once; overlapping files from one player are copies (e.g. raw/, or a
        // .mcpr converted to Flashback). The original .mcpr is preferred: it has real chunk unloads and timestamps.
        chosen.sort(Comparator.comparing((FileInfo f) -> f.path.toString().endsWith(".zip"))
                .thenComparing(f -> f.path.toString().contains("/raw/")).thenComparingLong(f -> f.date));
        List<FileInfo> result = new ArrayList<>();
        for (FileInfo f : chosen) {
            FileInfo dup = null;
            for (FileInfo kept : result) {
                long overlap = Math.min(kept.date + kept.durationMs, f.date + f.durationMs) - Math.max(kept.date, f.date);
                if (kept.selfUuid.equals(f.selfUuid) && overlap > Math.min(kept.durationMs, f.durationMs) / 2) { dup = kept; break; }
            }
            if (dup != null) {
                System.out.println("skipping " + f.path.getFileName() + ": duplicate of " + dup.path.getFileName());
                continue;
            }
            result.add(f);
        }
        result.sort(Comparator.comparingLong(f -> f.date));
        for (FileInfo f : result) System.out.println("using " + f.label());
        return result;
    }

    /**
     * Recorders' clocks drift apart by up to a second or so. The server's game time is sent to everyone in the
     * same tick, so matching game time samples between overlapping recordings gives the offset between them.
     */
    static void alignClocks(List<FileInfo> files) {
        int n = files.size();
        long[][] offset = new long[n][n];
        boolean[][] linked = new boolean[n][n];
        for (int a = 0; a < n; a++) {
            HashMap<Long, Long> byGameTime = new HashMap<>();
            FileInfo fa = files.get(a);
            for (int i = 0; i < fa.gameTimes.length; i++) byGameTime.putIfAbsent(fa.gameTimes[i], fa.date + fa.times[i]);
            for (int b = 0; b < n; b++) {
                if (a == b) continue;
                FileInfo fb = files.get(b);
                LongList diffs = new LongList();
                for (int i = 0; i < fb.gameTimes.length; i++) {
                    Long wa = byGameTime.get(fb.gameTimes[i]);
                    if (wa != null) diffs.add(fb.date + fb.times[i] - wa);
                }
                if (diffs.size >= 10) {
                    long[] d = diffs.toArray();
                    Arrays.sort(d);
                    offset[a][b] = d[d.length / 2];
                    linked[a][b] = true;
                }
            }
        }
        boolean[] seen = new boolean[n];
        Integer[] order = new Integer[n];
        for (int i = 0; i < n; i++) order[i] = i;
        Arrays.sort(order, Comparator.comparingLong(i -> -files.get(i).durationMs));
        for (int root : order) {
            if (seen[root]) continue;
            seen[root] = true;
            ArrayDeque<Integer> queue = new ArrayDeque<>(List.of(root));
            while (!queue.isEmpty()) {
                int a = queue.poll();
                for (int b = 0; b < n; b++) {
                    if (seen[b] || !linked[a][b]) continue;
                    seen[b] = true;
                    files.get(b).correction = files.get(a).correction - offset[a][b];
                    queue.add(b);
                }
            }
        }
        for (FileInfo f : files) {
            if (f.correction != 0) System.out.printf("clock offset %+d ms for %s%n", f.correction, f.label());
        }
    }

    /** Maps wall-clock time to replay ticks, squeezing out stretches where nobody was recording. */
    static final class Timeline {
        final long[] starts, ends, tickStarts;
        final long totalMs;

        Timeline(List<FileInfo> files, long gapMs) {
            List<long[]> spans = new ArrayList<>();
            for (FileInfo f : files) spans.add(new long[]{f.start(), f.end()});
            spans.sort(Comparator.comparingLong(s -> s[0]));
            List<long[]> merged = new ArrayList<>();
            for (long[] s : spans) {
                long[] last = merged.isEmpty() ? null : merged.getLast();
                if (last != null && s[0] <= last[1] + gapMs) last[1] = Math.max(last[1], s[1]);
                else merged.add(s.clone());
            }
            starts = new long[merged.size()];
            ends = new long[merged.size()];
            tickStarts = new long[merged.size()];
            long tick = 0, total = 0;
            for (int i = 0; i < merged.size(); i++) {
                starts[i] = merged.get(i)[0];
                ends[i] = merged.get(i)[1];
                tickStarts[i] = tick;
                tick += (ends[i] - starts[i]) / 50 + COMPRESSED_GAP_MS / 50;
                total += ends[i] - starts[i];
            }
            totalMs = total;
        }

        int session(long wall) {
            int i = Arrays.binarySearch(starts, wall);
            if (i < 0) i = Math.max(0, -i - 2);
            return i;
        }

        long wallOf(long tick) {
            int i = Arrays.binarySearch(tickStarts, tick);
            if (i < 0) i = Math.max(0, -i - 2);
            return starts[i] + (tick - tickStarts[i]) * 50;
        }

        long tick(long wall) {
            int i = session(wall);
            long within = Math.max(0, Math.min(wall, ends[i]) - starts[i]);
            return tickStarts[i] + within / 50;
        }
    }

    /** One input recording being streamed. */
    static final class Source {
        final FileInfo info;
        final int index;
        PacketStream stream;
        boolean opened, finished;
        long nextWall;
        byte[] nextPacket;

        Phase phase = Phase.LOGIN;
        final List<byte[]> config = new ArrayList<>();
        boolean inWorld;
        Level level;
        int selfId = Integer.MIN_VALUE;
        final HashMap<UUID, String> names = new HashMap<>();
        final TickPhase selfPhase = new TickPhase(), serverPhase = new TickPhase();

        Source(FileInfo info, int index) {
            this.info = info;
            this.index = index;
            this.nextWall = info.start();
        }

        void open(Path cacheDir) throws IOException {
            opened = true;
            stream = PacketStream.open(info.path, cacheDir);
            advance();
        }

        void advance() throws IOException {
            if (!stream.next()) { close(); return; }
            nextWall = info.start() + stream.time;
            nextPacket = stream.packet;
        }

        void close() throws IOException {
            finished = true;
            nextPacket = null;
            if (stream != null) stream.close();
            stream = null;
        }

        String name() { return info.selfName != null ? info.selfName : names.getOrDefault(info.selfUuid, info.selfUuid.toString().substring(0, 8)); }
    }

    static final class Level {
        final String dimension;
        byte[] spawnInfo;
        final LinkedHashMap<Long, ChunkState> chunks = new LinkedHashMap<>();
        final HashMap<Integer, Ent> entities = new HashMap<>();

        Level(String dimension) { this.dimension = dimension; }
    }

    static final class ChunkState {
        int cacheIndex;
        final List<Source> refs = new ArrayList<>(2);
        final LinkedHashMap<Object, byte[]> updates = new LinkedHashMap<>();
        long lightCounter;
        ChunkState(int cacheIndex) { this.cacheIndex = cacheIndex; }
    }

    static final class Ent {
        // state is what the replay shows; raw follows the server's packets, which relative moves build on.
        final EntityState state, raw;
        final Level level;
        final List<Source> trackers = new ArrayList<>(2);
        final List<Pose> samples = new ArrayList<>(4);
        Source owner;

        Ent(EntityState state, Level level) {
            this.state = state;
            this.level = level;
            this.raw = new EntityState(state.id, state.uuid, null);
            Pose.of(state, 0).applyTo(raw);
        }
    }

    static final class Pose {
        long time;
        double x, y, z;
        float yaw, pitch, headYaw;
        boolean onGround;

        static Pose of(EntityState e, long time) {
            Pose p = new Pose();
            p.time = time;
            p.x = e.x; p.y = e.y; p.z = e.z;
            p.yaw = e.yaw; p.pitch = e.pitch; p.headYaw = e.headYaw;
            p.onGround = e.onGround;
            return p;
        }

        void applyTo(EntityState e) {
            e.x = x; e.y = y; e.z = z;
            e.yaw = yaw; e.pitch = pitch; e.headYaw = headYaw;
            e.onGround = onGround;
        }

        double distanceSquared(Pose o) {
            double dx = x - o.x, dy = y - o.y, dz = z - o.z;
            return dx * dx + dy * dy + dz * dz;
        }

        static void lerp(Pose a, Pose b, double f, EntityState out) {
            out.x = a.x + (b.x - a.x) * f;
            out.y = a.y + (b.y - a.y) * f;
            out.z = a.z + (b.z - a.z) * f;
            out.yaw = lerpAngle(a.yaw, b.yaw, f);
            out.pitch = a.pitch + (b.pitch - a.pitch) * (float) f;
            out.headYaw = lerpAngle(a.headYaw, b.headYaw, f);
            out.onGround = b.onGround;
        }

        static float lerpAngle(float a, float b, double f) {
            float delta = ((b - a) % 360 + 540) % 360 - 180;
            return a + delta * (float) f;
        }
    }

    /** Estimates where on the 50 ms grid a recording's packets land, to strip arrival jitter off their timestamps. */
    static final class TickPhase {
        double cos, sin;
        boolean seeded;

        long snap(long wall) {
            double angle = 2 * Math.PI * Math.floorMod(wall, 50) / 50.0;
            if (!seeded) {
                cos = Math.cos(angle);
                sin = Math.sin(angle);
                seeded = true;
            } else {
                cos = cos * 0.98 + Math.cos(angle) * 0.02;
                sin = sin * 0.98 + Math.sin(angle) * 0.02;
            }
            double phase = Math.atan2(sin, cos) / (2 * Math.PI) * 50;
            if (phase < 0) phase += 50;
            return Math.round((wall - phase) / 50.0) * 50 + Math.round(phase);
        }
    }

    static final class DedupeEntry {
        int emitted;
        long lastSeen;
        final HashMap<Source, Integer> counts = new HashMap<>(4);
    }

    record Marker(long tick, int colour, String description, String dimension, double x, double y, double z) {}

    static final class Merger {
        final List<FileInfo> files;
        final Timeline timeline;
        final Path output;
        final Path work;

        final List<Source> sources = new ArrayList<>();
        final List<Source> active = new ArrayList<>();
        Source globalOwner;

        List<byte[]> configPackets;
        byte[] loginPacket;
        final LinkedHashMap<Object, byte[]> globals = new LinkedHashMap<>();
        long globalCounter;
        final HashSet<UUID> listedPlayers = new HashSet<>();
        final LinkedHashMap<String, Level> levels = new LinkedHashMap<>();
        final LinkedHashSet<Ent> interpolating = new LinkedHashSet<>();
        final HashMap<Long, DedupeEntry> dedupe = new HashMap<>();
        long lastDedupePrune;

        boolean started;
        long baseTick;
        long currentTick;
        String outDimension;
        int lastSession = -1;
        final List<Marker> markers = new ArrayList<>();

        final HashMap<ChunkHash, Integer> chunkCacheIndex = new HashMap<>();
        int chunkCacheCount;
        int cacheFile = -1, entriesInCacheFile;
        long cacheFileOffset;
        OutputStream chunkCacheOut;
        final List<Integer> cacheFiles = new ArrayList<>();
        final List<Integer> segmentFirstCacheFile = new ArrayList<>();
        final HashMap<Integer, long[]> cacheOffsets = new HashMap<>();
        final HashMap<Integer, RandomAccessFile> cacheReaders = new HashMap<>();

        int flashbackChunk = -1;
        int ticksInChunk;
        OutputStream actionOut;
        final List<Integer> chunkDurations = new ArrayList<>();
        long packetCount, droppedErrors;
        long nextProgress;

        Merger(List<FileInfo> files, Timeline timeline, Path output) throws IOException {
            this.files = files;
            this.timeline = timeline;
            this.output = output;
            Files.createDirectories(output.toAbsolutePath().getParent());
            this.work = Files.createTempDirectory(output.toAbsolutePath().getParent(), ".merge-");
        }

        void run() throws Exception {
            PriorityQueue<Source> queue = new PriorityQueue<>(Comparator.comparingLong((Source s) -> s.nextWall).thenComparingInt(s -> s.index));
            for (int i = 0; i < files.size(); i++) {
                Source s = new Source(files.get(i), i);
                sources.add(s);
                queue.add(s);
            }
            try {
                while (!queue.isEmpty()) {
                    Source s = queue.poll();
                    if (!s.opened) {
                        s.open(work.resolve("chunks" + s.index));
                    } else {
                        long wall = s.nextWall;
                        byte[] packet = s.nextPacket;
                        packetCount++;
                        try {
                            handle(s, wall, packet);
                        } catch (RuntimeException e) {
                            if (droppedErrors++ < 20) System.err.println("bad packet in " + s.info.path.getFileName() + ": " + e);
                        }
                        s.advance();
                    }
                    if (s.finished) {
                        leave(s);
                        s.inWorld = false;
                    } else {
                        queue.add(s);
                    }
                    if (started && s.nextWall > nextProgress) {
                        nextProgress = s.nextWall + 30 * 60_000;
                        System.out.printf("  %s  tick %,d  %,d packets  %,d cached chunks%n",
                                MARKER_TIME.format(Instant.ofEpochMilli(s.nextWall)), currentTick, packetCount, chunkCacheCount);
                    }
                }
            } finally {
                for (Source s : sources) if (s.stream != null) s.stream.close();
            }
            if (!started) throw new IOException("no recording reached the play phase");
            if (actionOut == null) startFlashbackChunk();
            finishFlashbackChunk();
            closeChunkCacheFile();
            for (RandomAccessFile raf : cacheReaders.values()) raf.close();
            writeArchive();
            deleteRecursively(work);
            if (droppedErrors > 0) System.out.println(droppedErrors + " malformed packets skipped");
        }

        void handle(Source s, long wall, byte[] packet) throws IOException {
            Reader r = new Reader(packet);
            int id = r.varInt();
            switch (s.phase) {
                case LOGIN -> { if (id == L_LOGIN_FINISHED) { s.phase = Phase.CONFIGURATION; s.config.clear(); } }
                case CONFIGURATION -> {
                    if (id == C_FINISH) {
                        s.phase = Phase.PLAY;
                        if (configPackets == null) configPackets = new ArrayList<>(s.config);
                        s.config.clear();
                    } else if (configPackets == null && !(id < CONFIG_DROPPED.length && CONFIG_DROPPED[id])) {
                        s.config.add(packet);
                    }
                }
                case PLAY -> {
                    if (started) advanceTo(wall);
                    handlePlay(s, id, r, packet, wall);
                }
            }
        }

        void advanceTo(long wall) throws IOException {
            int session = timeline.session(wall);
            long tick = timeline.tick(wall) - baseTick;
            if (session != lastSession && tick >= currentTick) {
                if (lastSession != -1) markers.add(new Marker(tick, 0xFFFFFF, "Session " + (session + 1) + ": "
                        + MARKER_TIME.format(Instant.ofEpochMilli(timeline.starts[session])), null, 0, 0, 0));
                lastSession = session;
            }
            while (currentTick < tick) {
                if (actionOut == null) {
                    startFlashbackChunk();
                } else if (ticksInChunk >= SEGMENT_TICKS) {
                    finishFlashbackChunk();
                    startFlashbackChunk();
                }
                emitInterpolatedMoves();
                action(A_NEXT_TICK, new byte[0]);
                ticksInChunk++;
                currentTick++;
            }
        }

        void handlePlay(Source s, int id, Reader r, byte[] packet, long wall) throws IOException {
            if (id == P_LOGIN) {
                handleLogin(s, r, packet, wall);
                return;
            }
            if (!s.inWorld) return;
            if (id == P_START_CONFIGURATION) {
                leave(s);
                s.inWorld = false;
                s.phase = Phase.CONFIGURATION;
                s.config.clear();
                return;
            }
            if (id == P_RESPAWN) {
                handleRespawn(s, r, packet);
                return;
            }
            if (id == P_FORGET_LEVEL_CHUNK) {
                releaseChunk(s, s.level, r.int64());
                return;
            }
            if (id == P_PLAYER_INFO_UPDATE) readProfileNames(new Reader(packet, 1), s.names);

            if (GLOBAL.contains(id)) {
                if (s == globalOwner) handleGlobal(id, r, packet);
                return;
            }
            if (DEDUPED_CHAT.contains(id)) {
                byte[] chat = id == P_PLAYER_CHAT ? playerChatToSystemChat(r) : packet;
                if (chat == null) return;
                if (id == P_SYSTEM_CHAT && packet[packet.length - 1] != 0) return; // action bar overlay
                if (firstOccurrence(s, wall, 0, chat)) game(chat);
                return;
            }
            if (id == P_GAME_EVENT) {
                int type = r.uint8();
                if (s == globalOwner && (type == 1 || type == 2 || type == 7 || type == 8)) {
                    putGlobal(type == 7 ? "rainlevel" : type == 8 ? "thunder" : "rain", packet);
                    game(packet);
                }
                return;
            }
            if (DEDUPED_EVENTS.contains(id)) {
                Level level = id == P_MAP_ITEM_DATA ? null : s.level;
                if (firstOccurrence(s, wall, level == null ? 0 : level.dimension.hashCode(), packet)) {
                    if (level != null) gameIn(level, packet);
                    else game(packet);
                }
                return;
            }
            handleWorld(s, id, r, packet, wall);
        }

        void handleLogin(Source s, Reader r, byte[] packet, long wall) throws IOException {
            if (s.inWorld) leave(s);
            int self = r.int32();
            s.selfId = self < 0 ? ~self : self;
            r.bool();
            int count = r.varInt();
            for (int i = 0; i < count; i++) r.string();
            r.varInt(); r.varInt(); r.varInt();
            r.bool(); r.bool(); r.bool();
            int spawnStart = r.pos;
            r.varInt();
            String dimension = r.string();
            Level level = level(dimension, Arrays.copyOfRange(packet, spawnStart, packet.length - 2));

            if (!started) {
                started = true;
                baseTick = timeline.tick(wall);
                currentTick = 0;
                lastSession = timeline.session(wall);
                // No local player: every recorder is spawned as a normal player so any of them can be spectated.
                loginPacket = packet.clone();
                int idOffset = 1;
                loginPacket[idOffset] = loginPacket[idOffset + 1] = loginPacket[idOffset + 2] = loginPacket[idOffset + 3] = (byte) 0xFF;
            }
            s.inWorld = true;
            s.level = level;
            if (!active.contains(s)) active.add(s);
            if (globalOwner == null) globalOwner = s;
            markers.add(new Marker(currentTick, colour(s), s.name() + " joined", null, 0, 0, 0));
        }

        void handleRespawn(Source s, Reader r, byte[] packet) throws IOException {
            r.varInt();
            String dimension = r.string();
            Level old = s.level;
            Ent self = old.entities.get(s.selfId);
            releaseAll(s);
            s.level = level(dimension, Arrays.copyOfRange(packet, 1, packet.length - 1));
            if (!dimension.equals(old.dimension)) {
                EntityState pos = self == null ? null : self.state;
                markers.add(new Marker(currentTick, colour(s), s.name() + " -> " + shortDimension(dimension), dimension,
                        pos == null ? 0 : pos.x, pos == null ? 0 : pos.y, pos == null ? 0 : pos.z));
            }
        }

        void leave(Source s) throws IOException {
            if (!s.inWorld) return;
            releaseAll(s);
            active.remove(s);
            markers.add(new Marker(currentTick, colour(s), s.name() + " left", null, 0, 0, 0));
            if (globalOwner == s) {
                globalOwner = active.isEmpty() ? null : active.getFirst();
                if (globalOwner == null) clearPlayerList();
            }
        }

        // When everyone has left, the tab list would otherwise keep stale players into the next session.
        void clearPlayerList() throws IOException {
            if (!listedPlayers.isEmpty()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                DataOutputStream data = new DataOutputStream(out);
                writeVarInt(out, P_PLAYER_INFO_REMOVE);
                writeVarInt(out, listedPlayers.size());
                for (UUID uuid : listedPlayers) { data.writeLong(uuid.getMostSignificantBits()); data.writeLong(uuid.getLeastSignificantBits()); }
                game(out.toByteArray());
            }
            listedPlayers.clear();
            globals.clear();
        }

        Level level(String dimension, byte[] spawnInfo) {
            Level level = levels.computeIfAbsent(dimension, Level::new);
            if (level.spawnInfo == null) level.spawnInfo = spawnInfo;
            return level;
        }

        void releaseAll(Source s) throws IOException {
            Level level = s.level;
            if (level == null) return;
            List<Integer> removed = new ArrayList<>();
            for (Iterator<Ent> it = level.entities.values().iterator(); it.hasNext(); ) {
                Ent e = it.next();
                if (!e.trackers.remove(s)) continue;
                if (e.trackers.isEmpty()) {
                    it.remove();
                    interpolating.remove(e);
                    removed.add(e.state.id);
                } else if (e.owner == s) {
                    e.owner = pickOwner(e);
                }
            }
            if (!removed.isEmpty()) gameIn(level, removeEntitiesPacket(removed));
            for (Iterator<ChunkState> it = level.chunks.values().iterator(); it.hasNext(); ) {
                ChunkState c = it.next();
                if (c.refs.remove(s) && c.refs.isEmpty()) it.remove();
            }
        }

        void releaseChunk(Source s, Level level, long key) {
            ChunkState c = level.chunks.get(key);
            if (c != null && c.refs.remove(s) && c.refs.isEmpty()) level.chunks.remove(key);
        }

        Source pickOwner(Ent e) {
            for (Source t : e.trackers) if (t.selfId == e.state.id) return t;
            return e.trackers.getFirst();
        }

        void handleGlobal(int id, Reader r, byte[] packet) throws IOException {
            switch (id) {
                case P_PLAYER_INFO_UPDATE -> {
                    int actions = r.uint8();
                    if ((actions & 1) != 0) {
                        HashMap<UUID, String> added = new HashMap<>();
                        readProfileNames(new Reader(packet, 1), added);
                        listedPlayers.addAll(added.keySet());
                    }
                    if (actions != 0x10) putGlobal(null, packet);
                }
                case P_PLAYER_INFO_REMOVE -> {
                    int count = r.varInt();
                    for (int i = 0; i < count; i++) listedPlayers.remove(new UUID(r.int64(), r.int64()));
                    putGlobal(null, packet);
                }
                case P_BOSS_EVENT -> {
                    String uuid = new UUID(r.int64(), r.int64()).toString();
                    int op = r.varInt();
                    if (op == 0 || op == 1) globals.keySet().removeIf(k -> k instanceof String str && str.startsWith("boss" + uuid));
                    if (op != 1) putGlobal("boss" + uuid + ":" + op, packet);
                }
                case P_SET_SCORE -> putGlobal("score" + r.string() + "\0" + r.string(), packet);
                case P_RESET_SCORE -> {
                    String owner = r.string();
                    String objective = r.bool() ? r.string() : null;
                    String prefix = "score" + owner + "\0" + (objective == null ? "" : objective);
                    globals.keySet().removeIf(k -> k instanceof String str && (objective == null ? str.startsWith(prefix) : str.equals(prefix)));
                }
                case P_INITIALIZE_BORDER -> {
                    globals.keySet().removeIf(k -> k instanceof String str && str.startsWith("g9"));
                    putGlobal("g" + id, packet);
                }
                case P_SET_PLAYER_TEAM, P_SET_OBJECTIVE, P_SET_DISPLAY_OBJECTIVE, P_RESOURCE_PACK_PUSH, P_RESOURCE_PACK_POP -> putGlobal(null, packet);
                default -> putGlobal(id == P_TAB_LIST ? "tab" : id == P_SET_BORDER_CENTER || id == P_SET_BORDER_LERP_SIZE
                        || id == P_SET_BORDER_SIZE || id == P_SET_BORDER_WARNING_DELAY || id == P_SET_BORDER_WARNING_DISTANCE
                        ? "g9" + id : "g" + id, packet);
            }
            game(packet);
        }

        void handleWorld(Source s, int id, Reader r, byte[] packet, long wall) throws IOException {
            Level level = s.level;
            switch (id) {
                case P_LEVEL_CHUNK_WITH_LIGHT -> {
                    int x = r.int32(), z = r.int32();
                    long key = chunkKey(x, z);
                    ChunkState c = level.chunks.get(key);
                    if (c != null) {
                        if (!c.refs.contains(s)) c.refs.add(s);
                        if (c.refs.getFirst() != s) return;
                        // The owner being sent a chunk it already has means the server refreshed it.
                        int index = cacheChunk(packet);
                        if (index == c.cacheIndex) return;
                        c.cacheIndex = index;
                        c.updates.clear();
                        switchLevel(level);
                        action(A_CHUNK, varIntBytes(index));
                        return;
                    }
                    c = new ChunkState(cacheChunk(packet));
                    c.refs.add(s);
                    level.chunks.put(key, c);
                    switchLevel(level);
                    action(A_CHUNK, varIntBytes(c.cacheIndex));
                }
                case P_BLOCK_UPDATE, P_BLOCK_ENTITY_DATA -> {
                    long pos = r.int64();
                    ChunkState c = level.chunks.get(chunkKey((int) (pos >> 38) >> 4, (int) (pos << 26 >> 38) >> 4));
                    if (c == null || c.refs.getFirst() != s) return;
                    c.updates.remove(id + ":" + pos);
                    c.updates.put(id + ":" + pos, packet);
                    gameIn(level, packet);
                }
                case P_SECTION_BLOCKS_UPDATE -> {
                    long section = r.int64();
                    int sx = (int) (section >> 42), sy = (int) (section << 44 >> 44), sz = (int) (section << 22 >> 42);
                    ChunkState c = level.chunks.get(chunkKey(sx, sz));
                    if (c == null || c.refs.getFirst() != s) return;
                    // Stored per block so a chunk's snapshot state stays bounded by the blocks that changed.
                    int count = r.varInt();
                    for (int i = 0; i < count; i++) {
                        long entry = r.varLong();
                        int state = (int) (entry >>> 12);
                        int lx = (int) (entry >>> 8 & 15), lz = (int) (entry >>> 4 & 15), ly = (int) (entry & 15);
                        long pos = blockPos(sx * 16 + lx, sy * 16 + ly, sz * 16 + lz);
                        ByteArrayOutputStream single = new ByteArrayOutputStream(16);
                        writeVarInt(single, P_BLOCK_UPDATE);
                        new DataOutputStream(single).writeLong(pos);
                        writeVarInt(single, state);
                        c.updates.remove(P_BLOCK_UPDATE + ":" + pos);
                        c.updates.put(P_BLOCK_UPDATE + ":" + pos, single.toByteArray());
                    }
                    gameIn(level, packet);
                }
                case P_LIGHT_UPDATE -> {
                    ChunkState c = level.chunks.get(chunkKey(r.varInt(), r.varInt()));
                    if (c == null || c.refs.getFirst() != s) return;
                    c.updates.put("light" + c.lightCounter++, packet);
                    c.updates.remove("light" + (c.lightCounter - 1 - MAX_LIGHT_UPDATES_PER_CHUNK));
                    gameIn(level, packet);
                }
                case P_ADD_ENTITY -> addEntity(s, level, r, packet, wall);
                case P_REMOVE_ENTITIES -> {
                    int count = r.varInt();
                    List<Integer> removed = new ArrayList<>();
                    for (int i = 0; i < count; i++) {
                        int entityId = r.varInt();
                        Ent e = level.entities.get(entityId);
                        if (e == null || !e.trackers.remove(s)) continue;
                        if (e.trackers.isEmpty()) {
                            level.entities.remove(entityId);
                            interpolating.remove(e);
                            removed.add(entityId);
                        } else if (e.owner == s) {
                            e.owner = pickOwner(e);
                        }
                    }
                    if (!removed.isEmpty()) gameIn(level, removeEntitiesPacket(removed));
                }
                case P_MOVE_ENTITY_POS, P_MOVE_ENTITY_POS_ROT -> {
                    Ent e = owned(s, level, r.varInt());
                    if (e == null) return;
                    EntityState st = e.raw;
                    int properties = r.varInt();
                    int steps = properties >>> 1;
                    if (steps == 0) {
                        st.x += r.int16() / 4096.0; st.y += r.int16() / 4096.0; st.z += r.int16() / 4096.0;
                    } else {
                        for (int i = 0; i < steps; i++) {
                            r.varInt();
                            st.x += r.int16() / 4096.0; st.y += r.int16() / 4096.0; st.z += r.int16() / 4096.0;
                        }
                    }
                    if (id == P_MOVE_ENTITY_POS_ROT) { st.yaw = angle(r.int8()); st.pitch = angle(r.int8()); }
                    st.onGround = (properties & 1) != 0;
                    pushSample(e, sampleTime(s, e, wall));
                }
                case P_MOVE_ENTITY_ROT -> {
                    Ent e = owned(s, level, r.varInt());
                    if (e == null) return;
                    e.raw.onGround = r.bool();
                    e.raw.yaw = angle(r.int8());
                    e.raw.pitch = angle(r.int8());
                    pushSample(e, sampleTime(s, e, wall));
                }
                case P_ROTATE_HEAD -> {
                    Ent e = owned(s, level, r.varInt());
                    if (e == null) return;
                    e.raw.headYaw = angle(r.int8());
                    pushSample(e, sampleTime(s, e, wall));
                }
                case P_ENTITY_POSITION_SYNC -> {
                    Ent e = owned(s, level, r.varInt());
                    if (e == null) return;
                    EntityState st = e.raw;
                    int pathType = r.varInt();
                    if (pathType == 0) {
                        st.x = r.float64(); st.y = r.float64(); st.z = r.float64();
                    } else {
                        int steps = r.varInt();
                        for (int i = 0; i < steps; i++) { st.x = r.float64(); st.y = r.float64(); st.z = r.float64(); r.varInt(); }
                    }
                    st.yaw = r.float32();
                    st.pitch = r.float32();
                    st.onGround = r.bool();
                    pushSample(e, sampleTime(s, e, wall));
                }
                case P_TELEPORT_ENTITY -> {
                    Ent e = owned(s, level, r.varInt());
                    if (e == null) return;
                    EntityState st = e.raw;
                    double x = r.float64(), y = r.float64(), z = r.float64();
                    r.float64(); r.float64(); r.float64();
                    float yaw = r.float32(), pitch = r.float32();
                    int relative = r.int32();
                    st.x = (relative & 1) != 0 ? st.x + x : x;
                    st.y = (relative & 2) != 0 ? st.y + y : y;
                    st.z = (relative & 4) != 0 ? st.z + z : z;
                    st.yaw = (relative & 8) != 0 ? st.yaw + yaw : yaw;
                    st.pitch = (relative & 16) != 0 ? st.pitch + pitch : pitch;
                    st.onGround = r.bool();
                    snapTo(e);
                    gameIn(level, packet);
                }
                case P_SET_ENTITY_DATA -> {
                    Ent e = owned(s, level, r.varInt());
                    if (e == null) return;
                    e.state.putExtra(singleEntityDataKey(r), packet);
                    gameIn(level, packet);
                }
                case P_SET_EQUIPMENT -> {
                    Ent e = owned(s, level, r.varInt());
                    if (e == null) return;
                    int slot = r.int8();
                    e.state.putExtra((slot & 0x80) == 0 ? "eq" + slot : null, packet);
                    gameIn(level, packet);
                }
                case P_UPDATE_ATTRIBUTES -> {
                    Ent e = owned(s, level, r.varInt());
                    if (e == null) return;
                    splitAttributes(e.state, r, packet);
                    gameIn(level, packet);
                }
                case P_UPDATE_MOB_EFFECT -> {
                    Ent e = owned(s, level, r.varInt());
                    if (e == null) return;
                    e.state.putExtra("fx" + r.varInt(), packet);
                    gameIn(level, packet);
                }
                case P_REMOVE_MOB_EFFECT -> {
                    Ent e = owned(s, level, r.varInt());
                    if (e == null) return;
                    e.state.extras.remove("fx" + r.varInt());
                    gameIn(level, packet);
                }
                case P_SET_PASSENGERS -> {
                    Ent e = owned(s, level, r.varInt());
                    if (e == null) return;
                    e.state.putExtra("passengers", packet);
                    gameIn(level, packet);
                }
                case P_SET_ENTITY_LINK -> {
                    Ent e = owned(s, level, r.int32());
                    if (e == null) return;
                    e.state.putExtra("link", packet);
                    gameIn(level, packet);
                }
                case P_ENTITY_EVENT -> { if (owned(s, level, r.int32()) != null) gameIn(level, packet); }
                case P_ANIMATE, P_DAMAGE_EVENT, P_HURT_ANIMATION, P_SET_ENTITY_MOTION, P_SWING_ANIMATION,
                     P_TAKE_ITEM_ENTITY, P_PROJECTILE_POWER -> { if (owned(s, level, r.varInt()) != null) gameIn(level, packet); }
                case P_SOUND_ENTITY -> {
                    if (r.varInt() == 0) { r.string(); if (r.bool()) r.float32(); }
                    r.varInt();
                    if (owned(s, level, r.varInt()) != null) gameIn(level, packet);
                }
                default -> {
                    // Remaining packets describe the recording player's own client (inventory, camera, abilities, ...).
                }
            }
        }

        void addEntity(Source s, Level level, Reader r, byte[] packet, long wall) throws IOException {
            int entityId = r.varInt();
            UUID uuid = new UUID(r.int64(), r.int64());
            r.varInt();
            double x = r.float64(), y = r.float64(), z = r.float64();
            r.lpVec3();
            float pitch = angle(r.int8()), yaw = angle(r.int8()), head = angle(r.int8());

            Ent e = level.entities.get(entityId);
            if (e != null && !e.state.uuid.equals(uuid)) {
                level.entities.remove(entityId);
                interpolating.remove(e);
                gameIn(level, removeEntitiesPacket(List.of(entityId)));
                e = null;
            }
            if (e != null) {
                if (!e.trackers.contains(s)) e.trackers.add(s);
                if (s.selfId == entityId && e.owner != s) {
                    e.owner = s;
                    EntityState st = e.raw;
                    st.x = x; st.y = y; st.z = z; st.yaw = yaw; st.pitch = pitch; st.headYaw = head;
                    pushSample(e, sampleTime(s, e, wall));
                }
                return;
            }
            EntityState st = new EntityState(entityId, uuid, packet);
            st.x = x; st.y = y; st.z = z; st.yaw = yaw; st.pitch = pitch; st.headYaw = head;
            e = new Ent(st, level);
            e.trackers.add(s);
            e.owner = s;
            level.entities.put(entityId, e);
            gameIn(level, packet);
        }

        long sampleTime(Source s, Ent e, long wall) {
            return (e.state.id == s.selfId ? s.selfPhase : s.serverPhase).snap(wall);
        }

        Ent owned(Source s, Level level, int entityId) {
            Ent e = level.entities.get(entityId);
            return e != null && e.owner == s ? e : null;
        }

        /** True the first time this many copies of an identical packet have been seen from any one source. */
        boolean firstOccurrence(Source s, long wall, int salt, byte[] packet) {
            if (wall - lastDedupePrune > DEDUPE_WINDOW_MS) {
                long cutoff = wall - DEDUPE_WINDOW_MS;
                dedupe.values().removeIf(d -> d.lastSeen < cutoff);
                lastDedupePrune = wall;
            }
            DedupeEntry d = dedupe.computeIfAbsent(hash64(packet) * 31 + salt, k -> new DedupeEntry());
            d.lastSeen = wall;
            int count = d.counts.merge(s, 1, Integer::sum);
            if (count > d.emitted) {
                d.emitted = count;
                return true;
            }
            return false;
        }

        void putGlobal(Object key, byte[] packet) {
            if (key == null) key = globalCounter++;
            else globals.remove(key);
            globals.put(key, packet);
        }

        void switchLevel(Level level) throws IOException {
            if (level.dimension.equals(outDimension)) return;
            action(A_SET_LEVEL, level.spawnInfo);
            outDimension = level.dimension;
        }

        void gameIn(Level level, byte[] packet) throws IOException {
            switchLevel(level);
            game(packet);
        }

        void game(byte[] packet) throws IOException {
            action(A_GAME, packet);
        }

        /*
         * Movement packets arrive with network jitter, so they land unevenly on replay ticks and Flashback's fixed
         * client-side lerp turns that into visible stutter. Positions are instead buffered as timed samples and
         * re-emitted once per tick, interpolated a little behind real time.
         */
        void pushSample(Ent e, long time) {
            List<Pose> q = e.samples;
            if (q.isEmpty()) q.add(Pose.of(e.state, time - MAX_SAMPLE_GAP_MS));
            Pose last = q.getLast();
            if (q.size() == 1 && last.time < time - MAX_SAMPLE_GAP_MS) last.time = time - MAX_SAMPLE_GAP_MS;
            Pose p = Pose.of(e.raw, time);
            if (time <= last.time) {
                if (q.size() > 1) {
                    p.time = last.time;
                    q.set(q.size() - 1, p);
                } else {
                    p.time = last.time + 1;
                    q.add(p);
                }
            } else if (last.distanceSquared(p) > SNAP_DISTANCE * SNAP_DISTANCE) {
                q.clear();
                q.add(p);
            } else {
                q.add(p);
            }
            interpolating.add(e);
        }

        void snapTo(Ent e) {
            e.samples.clear();
            interpolating.remove(e);
            Pose.of(e.raw, 0).applyTo(e.state);
        }

        void emitInterpolatedMoves() throws IOException {
            if (interpolating.isEmpty()) return;
            long render = timeline.wallOf(currentTick + baseTick) - INTERPOLATION_DELAY_MS;
            List<Ent> moved = new ArrayList<>();
            for (Iterator<Ent> it = interpolating.iterator(); it.hasNext(); ) {
                Ent e = it.next();
                List<Pose> q = e.samples;
                while (q.size() >= 2 && q.get(1).time <= render) q.removeFirst();
                Pose a = q.getFirst();
                if (a.time > render) continue;
                if (q.size() == 1) {
                    a.applyTo(e.state);
                    it.remove();
                } else {
                    Pose b = q.get(1);
                    Pose.lerp(a, b, (render - a.time) / (double) (b.time - a.time), e.state);
                }
                moved.add(e);
            }
            if (!moved.isEmpty()) action(A_MOVE, encodeMoves(moved));
        }

        byte[] encodeMoves(List<Ent> moved) throws IOException {
            LinkedHashMap<Level, List<EntityState>> byLevel = new LinkedHashMap<>();
            for (Ent e : moved) byLevel.computeIfAbsent(e.level, k -> new ArrayList<>()).add(e.state);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream data = new DataOutputStream(bytes);
            writeVarInt(bytes, byLevel.size());
            for (Map.Entry<Level, List<EntityState>> entry : byLevel.entrySet()) {
                writeString(bytes, entry.getKey().dimension);
                writeVarInt(bytes, entry.getValue().size());
                for (EntityState e : entry.getValue()) {
                    writeVarInt(bytes, e.id);
                    data.writeDouble(e.x); data.writeDouble(e.y); data.writeDouble(e.z);
                    data.writeFloat(e.yaw); data.writeFloat(e.pitch); data.writeFloat(e.headYaw);
                    data.writeBoolean(e.onGround);
                }
            }
            return bytes.toByteArray();
        }

        static byte[] removeEntitiesPacket(List<Integer> ids) throws IOException {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            writeVarInt(out, P_REMOVE_ENTITIES);
            writeVarInt(out, ids.size());
            for (int id : ids) writeVarInt(out, id);
            return out.toByteArray();
        }

        /*
         * Flashback decodes a whole level_chunk_caches file (index / 10000) whenever it needs one chunk from it, so a
         * seek costs every file its snapshot and segment touch. Each segment starts a fresh, sparsely numbered file,
         * and chunk data older than CACHE_WINDOW_SEGMENTS is copied forward instead of referenced, which keeps a seek
         * down to a handful of small files.
         */
        int cacheChunk(byte[] packet) throws IOException {
            ChunkHash hash = ChunkHash.of(packet);
            Integer existing = chunkCacheIndex.get(hash);
            if (existing != null && existing / CHUNK_CACHE_SIZE >= oldestUsableCacheFile()) return existing;
            return writeCachedChunk(packet, hash);
        }

        int refreshCachedChunk(int index) throws IOException {
            if (index / CHUNK_CACHE_SIZE >= oldestUsableCacheFile()) return index;
            byte[] packet = readCachedChunk(index);
            return writeCachedChunk(packet, ChunkHash.of(packet));
        }

        int oldestUsableCacheFile() {
            int segment = flashbackChunk - CACHE_WINDOW_SEGMENTS;
            return segment < 0 ? 0 : segmentFirstCacheFile.get(segment);
        }

        int writeCachedChunk(byte[] packet, ChunkHash hash) throws IOException {
            if (chunkCacheOut == null || entriesInCacheFile == CHUNK_CACHE_SIZE) startCacheFile();
            int index = cacheFile * CHUNK_CACHE_SIZE + entriesInCacheFile;
            cacheOffsets.get(cacheFile)[entriesInCacheFile++] = cacheFileOffset;
            new DataOutputStream(chunkCacheOut).writeInt(packet.length);
            chunkCacheOut.write(packet);
            cacheFileOffset += 4 + packet.length;
            chunkCacheIndex.put(hash, index);
            chunkCacheCount++;
            return index;
        }

        void startCacheFile() throws IOException {
            if (chunkCacheOut != null && entriesInCacheFile == 0) return;
            closeChunkCacheFile();
            cacheFile++;
            entriesInCacheFile = 0;
            cacheFileOffset = 0;
            chunkCacheOut = new BufferedOutputStream(Files.newOutputStream(work.resolve("cache" + cacheFile)), 1 << 20);
            cacheFiles.add(cacheFile);
            cacheOffsets.put(cacheFile, new long[CHUNK_CACHE_SIZE]);
        }

        byte[] readCachedChunk(int index) throws IOException {
            int file = index / CHUNK_CACHE_SIZE;
            if (file == cacheFile && chunkCacheOut != null) chunkCacheOut.flush();
            RandomAccessFile raf = cacheReaders.get(file);
            if (raf == null) {
                raf = new RandomAccessFile(work.resolve("cache" + file).toFile(), "r");
                cacheReaders.put(file, raf);
            }
            raf.seek(cacheOffsets.get(file)[index % CHUNK_CACHE_SIZE]);
            byte[] packet = new byte[raf.readInt()];
            raf.readFully(packet);
            return packet;
        }

        void closeChunkCacheFile() throws IOException {
            if (chunkCacheOut != null) chunkCacheOut.close();
            chunkCacheOut = null;
        }

        void action(String action, byte[] payload) throws IOException {
            if (actionOut == null) return;
            writeMergedAction(actionOut, action, payload);
        }

        void startFlashbackChunk() throws IOException {
            flashbackChunk++;
            ticksInChunk = 0;
            startCacheFile();
            segmentFirstCacheFile.add(cacheFile);
            ByteArrayOutputStream snapshot = new ByteArrayOutputStream();
            writeSnapshot(snapshot);
            actionOut = new BufferedOutputStream(Files.newOutputStream(work.resolve("c" + flashbackChunk + ".flashback")), 1 << 20);
            DataOutputStream data = new DataOutputStream(actionOut);
            data.writeInt(FLASHBACK_MAGIC);
            writeVarInt(actionOut, MERGED_ACTIONS.size());
            for (String a : MERGED_ACTIONS) writeString(actionOut, a);
            data.writeInt(snapshot.size());
            snapshot.writeTo(actionOut);
        }

        void finishFlashbackChunk() throws IOException {
            if (actionOut == null) return;
            actionOut.close();
            actionOut = null;
            chunkDurations.add(ticksInChunk);
        }

        void writeSnapshot(OutputStream out) throws IOException {
            for (byte[] packet : configPackets) writeMergedAction(out, A_CONFIG, packet);
            writeMergedAction(out, A_GAME, loginPacket);
            for (byte[] packet : globals.values()) writeMergedAction(out, A_GAME, packet);

            List<Ent> all = new ArrayList<>();
            for (Level level : levels.values()) {
                if (level.chunks.isEmpty() && level.entities.isEmpty()) continue;
                writeMergedAction(out, A_SET_LEVEL, level.spawnInfo);
                for (ChunkState c : level.chunks.values()) {
                    c.cacheIndex = refreshCachedChunk(c.cacheIndex);
                    writeMergedAction(out, A_CHUNK, varIntBytes(c.cacheIndex));
                    for (byte[] update : c.updates.values()) writeMergedAction(out, A_GAME, update);
                }
                for (Ent e : level.entities.values()) writeMergedAction(out, A_GAME, e.state.addPacket);
                for (Ent e : level.entities.values()) {
                    for (byte[] extra : e.state.extras.values()) writeMergedAction(out, A_GAME, extra);
                }
                all.addAll(level.entities.values());
            }
            if (!all.isEmpty()) writeMergedAction(out, A_MOVE, encodeMoves(all));
            Level current = outDimension == null ? null : levels.get(outDimension);
            if (current != null) writeMergedAction(out, A_SET_LEVEL, current.spawnInfo);
        }

        void writeArchive() throws IOException {
            StringBuilder chunksJson = new StringBuilder();
            long totalTicks = 0;
            for (int i = 0; i < chunkDurations.size(); i++) {
                if (i > 0) chunksJson.append(',');
                chunksJson.append("\"c").append(i).append(".flashback\":{\"duration\":").append(chunkDurations.get(i))
                        .append(",\"forcePlaySnapshot\":false}");
                totalTicks += chunkDurations.get(i);
            }
            StringBuilder markersJson = new StringBuilder();
            HashSet<Long> usedTicks = new HashSet<>();
            for (Marker m : markers) {
                long tick = m.tick;
                while (!usedTicks.add(tick)) tick++;
                if (tick > totalTicks) continue;
                if (!markersJson.isEmpty()) markersJson.append(',');
                markersJson.append('"').append(tick).append("\":{\"colour\":").append(m.colour);
                if (m.dimension != null) {
                    markersJson.append(",\"position\":{\"position\":{\"x\":").append((float) m.x).append(",\"y\":").append((float) m.y)
                            .append(",\"z\":").append((float) m.z).append("},\"dimension\":").append(jsonQuote(m.dimension)).append('}');
                }
                markersJson.append(",\"description\":").append(jsonQuote(m.description)).append('}');
            }
            FileInfo first = files.getFirst();
            String world = jsonString(first.metadata, "customServerName");
            if (world == null) world = first.server;
            String name = output.getFileName().toString().replaceFirst("\\.zip$", "");
            String json = "{\"uuid\":\"" + UUID.randomUUID() + "\",\"name\":" + jsonQuote(name)
                    + ",\"version_string\":\"" + VERSION_STRING + "\""
                    + (world == null ? "" : ",\"world_name\":" + jsonQuote(world))
                    + ",\"data_version\":" + DATA_VERSION + ",\"protocol_version\":" + PROTOCOL
                    + ",\"total_ticks\":" + totalTicks
                    + ",\"markers\":{" + markersJson + "}"
                    + ",\"modVersions\":{\"" + MOD_ID + "\":\"" + MOD_VERSION + "\"}"
                    + ",\"chunks\":{" + chunksJson + "}}";

            byte[] icon = files.stream().map(f -> f.icon).filter(i -> i != null && i.length > 8 && i[0] == (byte) 0x89 && i[1] == 'P')
                    .findFirst().orElse(null);
            Path partial = output.resolveSibling(output.getFileName() + ".part");
            try (ZipOutputStream zip = new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(partial), 1 << 20))) {
                zip.putNextEntry(new ZipEntry("metadata.json"));
                zip.write(json.getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
                for (int i = 0; i < chunkDurations.size(); i++) {
                    zip.putNextEntry(new ZipEntry("c" + i + ".flashback"));
                    Files.copy(work.resolve("c" + i + ".flashback"), zip);
                    zip.closeEntry();
                }
                for (int i : cacheFiles) {
                    zip.putNextEntry(new ZipEntry("level_chunk_caches/" + i));
                    Files.copy(work.resolve("cache" + i), zip);
                    zip.closeEntry();
                }
                if (icon != null) {
                    zip.putNextEntry(new ZipEntry("icon.png"));
                    zip.write(icon);
                    zip.closeEntry();
                }
            }
            Files.move(partial, output, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            System.out.printf("%,d ticks (%.1f h), %d flashback chunks, %,d cached level chunks, %d markers, %,d packets%n",
                    totalTicks, totalTicks / 72000.0, chunkDurations.size(), chunkCacheCount, usedTicks.size(), packetCount);
        }

        static int colour(Source s) {
            int h = s.info.selfUuid.hashCode();
            float hue = (h & 0xFFFF) / 65535f;
            return java.awt.Color.HSBtoRGB(hue, 0.6f, 1f) & 0xFFFFFF;
        }
    }

    static void writeMergedAction(OutputStream out, String action, byte[] payload) throws IOException {
        writeVarInt(out, MERGED_ACTIONS.indexOf(action));
        new DataOutputStream(out).writeInt(payload.length);
        out.write(payload);
    }

    static String shortDimension(String dimension) {
        return dimension.startsWith("minecraft:") ? dimension.substring(10) : dimension;
    }

    static long blockPos(int x, int y, int z) {
        return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | (y & 0xFFF);
    }

    static long jsonLong(String json, String key) {
        var m = java.util.regex.Pattern.compile("\"" + key + "\"\\s*:\\s*(-?\\d+)").matcher(json);
        return m.find() ? Long.parseLong(m.group(1)) : -1;
    }

    static void readProfileNames(Reader r, Map<UUID, String> names) {
        try {
            int actions = r.uint8();
            if ((actions & 1) == 0) return;
            int count = r.varInt();
            for (int i = 0; i < count; i++) {
                UUID uuid = new UUID(r.int64(), r.int64());
                names.put(uuid, r.string());
                int properties = r.varInt();
                for (int p = 0; p < properties; p++) { r.string(); r.string(); if (r.bool()) r.string(); }
                if ((actions & 2) != 0 && r.bool()) { r.skip(16 + 8); r.skip(r.varInt()); r.skip(r.varInt()); }
                if ((actions & 4) != 0) r.varInt();
                if ((actions & 8) != 0) r.bool();
                if ((actions & 16) != 0) r.varInt();
                if ((actions & 32) != 0 && r.bool()) r.skipNbt(r.uint8());
                if ((actions & 64) != 0) r.varInt();
                if ((actions & 128) != 0) r.bool();
            }
        } catch (RuntimeException ignored) {
        }
    }

    static long hash64(byte[] data) {
        long h = 0xcbf29ce484222325L;
        for (byte b : data) { h ^= b; h *= 0x100000001b3L; }
        return h ^ data.length;
    }

    record ChunkHash(long a, long b, int length) {
        static ChunkHash of(byte[] packet) {
            try {
                byte[] d = MessageDigest.getInstance("SHA-1").digest(packet);
                long a = 0, b = 0;
                for (int i = 0; i < 8; i++) { a = a << 8 | (d[i] & 0xFF); b = b << 8 | (d[i + 8] & 0xFF); }
                return new ChunkHash(a, b, packet.length);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }

    static final class LongList {
        long[] data = new long[64];
        int size;
        void add(long v) { if (size == data.length) data = Arrays.copyOf(data, size * 2); data[size++] = v; }
        long[] toArray() { return Arrays.copyOf(data, size); }
    }
}
