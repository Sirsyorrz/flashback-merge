import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * A recording read back as a ReplayMod-style packet stream: login finished, configuration, then play packets,
 * each stamped with milliseconds since {@link #date}. ReplayMod files are that already; Flashback replays are
 * decoded from their actions so the merger can treat both the same way.
 */
abstract class PacketStream extends Protocol implements Closeable {
    String metadata;
    int protocol;
    String server;
    boolean singleplayer;
    long date, durationMs;
    byte[] icon;

    long time;
    byte[] packet;

    /** Moves to the next packet; false at the end of the recording. */
    abstract boolean next() throws IOException;

    /**
     * Opens a .mcpr or Flashback .zip. With a null {@code cacheDir}, Flashback chunk data isn't resolved (enough
     * for scanning); otherwise the replay's chunk caches are extracted there for lookup.
     */
    static PacketStream open(Path path, Path cacheDir) throws IOException {
        ZipFile zip = new ZipFile(path.toFile());
        try {
            if (zip.getEntry("metaData.json") != null && zip.getEntry("recording.tmcpr") != null) return new Mcpr(zip);
            if (zip.getEntry("metadata.json") != null) return new Flashback(zip, path, cacheDir);
            throw new IOException("not a ReplayMod or Flashback recording");
        } catch (IOException | RuntimeException e) {
            zip.close();
            throw e;
        }
    }

    static byte[] readEntry(ZipFile zip, String name) throws IOException {
        ZipEntry entry = zip.getEntry(name);
        if (entry == null) return null;
        try (InputStream in = zip.getInputStream(entry)) { return in.readAllBytes(); }
    }

    static final class Mcpr extends PacketStream {
        final ZipFile zip;
        final DataInputStream in;

        Mcpr(ZipFile zip) throws IOException {
            this.zip = zip;
            metadata = new String(readEntry(zip, "metaData.json"), StandardCharsets.UTF_8);
            icon = readEntry(zip, "thumb");
            singleplayer = metadata.contains("\"singleplayer\":true");
            protocol = jsonInt(metadata, "protocol");
            server = jsonString(metadata, "serverName");
            date = MergeReplays.jsonLong(metadata, "date");
            durationMs = jsonInt(metadata, "duration");
            in = new DataInputStream(new BufferedInputStream(zip.getInputStream(zip.getEntry("recording.tmcpr")), 1 << 20));
        }

        @Override
        boolean next() throws IOException {
            int ts;
            try { ts = in.readInt(); } catch (EOFException end) { return false; }
            int length = in.readInt();
            byte[] data = in.readNBytes(length);
            if (data.length != length) return false; // truncated tail from an interrupted recording
            time = ts;
            packet = data;
            return true;
        }

        @Override
        public void close() throws IOException { zip.close(); }
    }

    static final class Flashback extends PacketStream {
        static final String A_RTC = "flashback:action/real_time_clock_optional";
        static final int PLAYER_ENTITY_TYPE = 159;
        static final Pattern CHUNK_ENTRY = Pattern.compile("\"(c\\d+\\.flashback)\"\\s*:\\s*\\{([^}]*)}");
        static final Pattern DATE_IN_NAME = Pattern.compile("(\\d{4})[-_](\\d\\d)[-_](\\d\\d)[T_ ](\\d\\d)[-_:.](\\d\\d)[-_:.](\\d\\d)");

        record Timed(long time, byte[] packet) {}

        final ZipFile zip;
        final List<String> segments = new ArrayList<>();
        final List<Boolean> forceSnapshot = new ArrayList<>();
        final ArrayDeque<Timed> queue = new ArrayDeque<>();
        int segment = -1;
        DataInputStream in;
        String[] actions;

        final Path cacheDir;
        final Map<Integer, long[]> cacheOffsets = new HashMap<>();
        final Map<Integer, RandomAccessFile> cacheFiles = new HashMap<>();

        Phase phase = Phase.CONFIGURATION;
        long clock;
        int selfId = Integer.MIN_VALUE;
        UUID selfUuid;
        boolean selfNeedsSpawn;

        // Flashback doesn't record chunk unloads, so they're inferred from the recording player moving away.
        final HashSet<Long> loadedChunks = new HashSet<>();
        int selfChunkX, selfChunkZ, loadRadius, viewDistance = 32, ticksSinceUnloadCheck;
        boolean selfPositionKnown;

        Flashback(ZipFile zip, Path path, Path cacheDir) throws IOException {
            this.zip = zip;
            this.cacheDir = cacheDir;
            metadata = new String(readEntry(zip, "metadata.json"), StandardCharsets.UTF_8);
            if (metadata.contains("\"" + MergeReplays.MOD_ID + "\"")) throw new IOException("already a merged replay");
            icon = readEntry(zip, "icon.png");
            protocol = jsonInt(metadata, "protocol_version");
            server = jsonString(metadata, "world_name");
            Matcher m = CHUNK_ENTRY.matcher(metadata);
            while (m.find()) {
                segments.add(m.group(1));
                forceSnapshot.add(m.group(2).replace(" ", "").contains("\"forcePlaySnapshot\":true"));
            }
            if (segments.isEmpty()) throw new IOException("Flashback replay without any chunks");
            if (protocol != PROTOCOL) return;

            if (cacheDir != null) extractChunkCaches();
            openSegment();
            byte[] snapshot = in.readNBytes(in.readInt());
            Long rtc = firstRealTimeClock(snapshot);
            date = rtc != null ? rtc : fallbackDate(path);
            clock = date;
            emit(new byte[]{L_LOGIN_FINISHED});
            readActions(new DataInputStream(new ByteArrayInputStream(snapshot)));
        }

        long fallbackDate(Path path) {
            for (String name : new String[]{jsonString(metadata, "name"), path.getFileName().toString()}) {
                if (name == null) continue;
                Matcher m = DATE_IN_NAME.matcher(name);
                if (m.find()) {
                    return LocalDateTime.of(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)),
                            Integer.parseInt(m.group(4)), Integer.parseInt(m.group(5)), Integer.parseInt(m.group(6)))
                            .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
                }
            }
            ZipEntry meta = zip.getEntry("metadata.json");
            long ticks = Math.max(0, jsonInt(metadata, "total_ticks"));
            return (meta.getTime() > 0 ? meta.getTime() : System.currentTimeMillis()) - ticks * 50;
        }

        void openSegment() throws IOException {
            segment++;
            ZipEntry entry = zip.getEntry(segments.get(segment));
            if (entry == null) throw new IOException("missing " + segments.get(segment));
            in = new DataInputStream(new BufferedInputStream(zip.getInputStream(entry), 1 << 20));
            if (in.readInt() != FLASHBACK_MAGIC) throw new IOException(segments.get(segment) + " is not a Flashback chunk");
            Reader header = new Reader(readHeaderBytes());
            actions = new String[header.varInt()];
            for (int i = 0; i < actions.length; i++) actions[i] = header.string();
        }

        // The action table is a VarInt count of VarInt-prefixed strings; read just those bytes off the stream.
        byte[] readHeaderBytes() throws IOException {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            int count = readVarInt(in, out);
            for (int i = 0; i < count; i++) out.write(in.readNBytes(readVarInt(in, out)));
            return out.toByteArray();
        }

        static int readVarInt(DataInputStream in, ByteArrayOutputStream copy) throws IOException {
            int value = 0;
            for (int shift = 0; shift < 35; shift += 7) {
                int b = in.readUnsignedByte();
                if (copy != null) copy.write(b);
                value |= (b & 0x7F) << shift;
                if ((b & 0x80) == 0) return value;
            }
            throw new IOException("VarInt too long");
        }

        Long firstRealTimeClock(byte[] snapshot) {
            Reader r = new Reader(snapshot);
            while (r.remaining() > 0) {
                int action = r.varInt();
                int size = r.int32();
                if (A_RTC.equals(actions[action]) && size == 9 && snapshot[r.pos] == 0) {
                    r.skip(1);
                    return r.int64();
                }
                r.skip(size);
            }
            return null;
        }

        @Override
        boolean next() throws IOException {
            while (queue.isEmpty()) {
                if (in == null) return false;
                if (!readAction(in)) {
                    in.close();
                    in = null;
                    if (segment + 1 >= segments.size()) return false;
                    openSegment();
                    byte[] snapshot = in.readNBytes(in.readInt());
                    // Segments continue the same action stream; their snapshots only exist for seeking, unless
                    // the replay was stitched together from separate recordings.
                    if (forceSnapshot.get(segment)) readActions(new DataInputStream(new ByteArrayInputStream(snapshot)));
                }
            }
            Timed t = queue.poll();
            time = t.time;
            packet = t.packet;
            durationMs = Math.max(durationMs, time);
            return true;
        }

        void readActions(DataInputStream data) throws IOException {
            while (readAction(data)) {}
        }

        boolean readAction(DataInputStream data) throws IOException {
            int action;
            try { action = readVarInt(data, null); } catch (EOFException end) { return false; }
            int size = data.readInt();
            byte[] payload = data.readNBytes(size);
            if (payload.length != size) return false;
            handle(actions[action], payload);
            return true;
        }

        void handle(String action, byte[] payload) throws IOException {
            switch (action) {
                case A_NEXT_TICK -> {
                    clock += 50;
                    if (++ticksSinceUnloadCheck >= 20) {
                        ticksSinceUnloadCheck = 0;
                        unloadDistantChunks();
                    }
                }
                case A_RTC -> {
                    Reader r = new Reader(payload);
                    byte delta = r.int8();
                    if (delta == 0) clock = r.int64();
                    else clock += delta;
                }
                case A_CONFIG -> {
                    if (phase == Phase.PLAY) {
                        emit(varIntBytes(P_START_CONFIGURATION));
                        phase = Phase.CONFIGURATION;
                    }
                    emit(payload);
                }
                case A_GAME -> game(payload);
                case A_CHUNK -> {
                    if (cacheDir == null) return;
                    byte[] chunk = cachedChunk(new Reader(payload).varInt());
                    if (chunk == null) return;
                    Reader r = new Reader(chunk);
                    r.varInt();
                    int x = r.int32(), z = r.int32();
                    loadedChunks.add(chunkKey(x, z));
                    if (selfPositionKnown) {
                        int distance = Math.max(Math.abs(x - selfChunkX), Math.abs(z - selfChunkZ));
                        loadRadius = Math.min(viewDistance + 1, Math.max(loadRadius, distance));
                    }
                    game(chunk);
                }
                case A_CREATE_LOCAL_PLAYER -> {
                    Reader r = new Reader(payload);
                    selfUuid = new UUID(r.int64(), r.int64());
                    double x = r.float64(), y = r.float64(), z = r.float64();
                    float pitch = r.float32(), yaw = r.float32(), head = r.float32();
                    spawnSelf(x, y, z, yaw, pitch, head);
                }
                case A_MOVE -> moveEntities(new Reader(payload));
                default -> {
                    // First-person POV data, sub-tick player positions, voice chat and other optional extras.
                }
            }
        }

        void game(byte[] payload) throws IOException {
            if (phase == Phase.CONFIGURATION) {
                emit(new byte[]{C_FINISH});
                phase = Phase.PLAY;
            }
            Reader r = new Reader(payload);
            int id = r.varInt();
            if (id == P_LOGIN) {
                int self = r.int32();
                selfId = self < 0 ? ~self : self;
                r.bool();
                int levels = r.varInt();
                for (int i = 0; i < levels; i++) r.string();
                r.varInt();
                viewDistance = Math.max(2, r.varInt());
                selfNeedsSpawn = true;
                loadedChunks.clear();
                loadRadius = 0;
            } else if (id == P_RESPAWN) {
                selfNeedsSpawn = true;
                loadedChunks.clear();
            } else if (id == P_START_CONFIGURATION) {
                phase = Phase.CONFIGURATION;
            }
            emit(payload);
        }

        void spawnSelf(double x, double y, double z, float yaw, float pitch, float head) throws IOException {
            if (selfUuid == null || selfId == Integer.MIN_VALUE) return;
            ByteArrayOutputStream out = new ByteArrayOutputStream(64);
            DataOutputStream data = new DataOutputStream(out);
            writeVarInt(out, P_ADD_ENTITY);
            writeVarInt(out, selfId);
            data.writeLong(selfUuid.getMostSignificantBits());
            data.writeLong(selfUuid.getLeastSignificantBits());
            writeVarInt(out, PLAYER_ENTITY_TYPE);
            data.writeDouble(x); data.writeDouble(y); data.writeDouble(z);
            out.write(0);
            out.write(angleByte(pitch)); out.write(angleByte(yaw)); out.write(angleByte(head));
            writeVarInt(out, 0);
            emit(out.toByteArray());
            selfNeedsSpawn = false;
            trackSelf(x, z);
        }

        // Absolute positions become position-sync and head-rotation packets, which the merger reads like a server's.
        void moveEntities(Reader r) throws IOException {
            int levels = r.varInt();
            for (int l = 0; l < levels; l++) {
                r.string();
                int count = r.varInt();
                for (int i = 0; i < count; i++) {
                    int id = r.varInt();
                    double x = r.float64(), y = r.float64(), z = r.float64();
                    float yaw = r.float32(), pitch = r.float32(), head = r.float32();
                    boolean onGround = r.bool();
                    if (id == selfId) {
                        if (selfNeedsSpawn) spawnSelf(x, y, z, yaw, pitch, head);
                        trackSelf(x, z);
                    }
                    ByteArrayOutputStream out = new ByteArrayOutputStream(48);
                    DataOutputStream data = new DataOutputStream(out);
                    writeVarInt(out, P_ENTITY_POSITION_SYNC);
                    writeVarInt(out, id);
                    writeVarInt(out, 0);
                    data.writeDouble(x); data.writeDouble(y); data.writeDouble(z);
                    data.writeFloat(yaw); data.writeFloat(pitch);
                    data.writeBoolean(onGround);
                    emit(out.toByteArray());
                    out = new ByteArrayOutputStream(8);
                    writeVarInt(out, P_ROTATE_HEAD);
                    writeVarInt(out, id);
                    out.write(angleByte(head));
                    emit(out.toByteArray());
                }
            }
        }

        void trackSelf(double x, double z) {
            selfChunkX = (int) Math.floor(x) >> 4;
            selfChunkZ = (int) Math.floor(z) >> 4;
            selfPositionKnown = true;
        }

        void unloadDistantChunks() throws IOException {
            if (!selfPositionKnown || loadRadius == 0) return;
            int limit = loadRadius + 2;
            for (var it = loadedChunks.iterator(); it.hasNext(); ) {
                long key = it.next();
                int x = (int) key, z = (int) (key >> 32);
                if (Math.abs(x - selfChunkX) <= limit && Math.abs(z - selfChunkZ) <= limit) continue;
                it.remove();
                ByteArrayOutputStream out = new ByteArrayOutputStream(9);
                writeVarInt(out, P_FORGET_LEVEL_CHUNK);
                new DataOutputStream(out).writeLong(key);
                emit(out.toByteArray());
            }
        }

        static int angleByte(float degrees) {
            return Math.round(degrees * 256f / 360f) & 0xFF;
        }

        void emit(byte[] data) {
            queue.add(new Timed(clock - date, data));
        }

        void extractChunkCaches() throws IOException {
            Files.createDirectories(cacheDir);
            for (var entries = zip.entries(); entries.hasMoreElements(); ) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (!name.startsWith("level_chunk_caches/") || entry.isDirectory()) continue;
                int file;
                try { file = Integer.parseInt(name.substring("level_chunk_caches/".length())); } catch (NumberFormatException e) { continue; }
                Path target = cacheDir.resolve(String.valueOf(file));
                long[] offsets = new long[CHUNK_CACHE_SIZE];
                int count = 0;
                long offset = 0;
                try (DataInputStream src = new DataInputStream(new BufferedInputStream(zip.getInputStream(entry), 1 << 20));
                     var dst = new BufferedOutputStream(Files.newOutputStream(target), 1 << 20)) {
                    while (count < CHUNK_CACHE_SIZE) {
                        int size;
                        try { size = src.readInt(); } catch (EOFException end) { break; }
                        byte[] chunk = src.readNBytes(size);
                        if (chunk.length != size) break;
                        offsets[count++] = offset;
                        new DataOutputStream(dst).writeInt(size);
                        dst.write(chunk);
                        offset += 4 + size;
                    }
                }
                cacheOffsets.put(file, Arrays.copyOf(offsets, count));
            }
        }

        byte[] cachedChunk(int index) throws IOException {
            int file = index / CHUNK_CACHE_SIZE;
            long[] offsets = cacheOffsets.get(file);
            if (offsets == null || index % CHUNK_CACHE_SIZE >= offsets.length) return null;
            RandomAccessFile raf = cacheFiles.get(file);
            if (raf == null) {
                raf = new RandomAccessFile(cacheDir.resolve(String.valueOf(file)).toFile(), "r");
                cacheFiles.put(file, raf);
            }
            raf.seek(offsets[index % CHUNK_CACHE_SIZE]);
            byte[] chunk = new byte[raf.readInt()];
            raf.readFully(chunk);
            return chunk;
        }

        @Override
        public void close() throws IOException {
            for (RandomAccessFile raf : cacheFiles.values()) raf.close();
            if (in != null) in.close();
            zip.close();
            if (cacheDir != null && Files.exists(cacheDir)) deleteRecursively(cacheDir);
        }
    }
}
