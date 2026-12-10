import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Minecraft 26.3 protocol constants, packet reading helpers and Flashback format bits shared by the merger. */
class Protocol {
    static final int PROTOCOL = 777;
    static final int DATA_VERSION = 5023;
    static final String VERSION_STRING = "26.3";

    static final int FLASHBACK_MAGIC = 0xD780E884;
    static final int CHUNK_CACHE_SIZE = 10000;
    static final int MAX_UNKEYED_EXTRAS_PER_ENTITY = 128;

    static final String A_NEXT_TICK = "flashback:action/next_tick";
    static final String A_GAME = "flashback:action/game_packet";
    static final String A_CONFIG = "flashback:action/configuration_packet";
    static final String A_CREATE_LOCAL_PLAYER = "flashback:action/create_local_player";
    static final String A_MOVE = "flashback:action/move_entities";
    static final String A_CHUNK = "flashback:action/level_chunk_cached";

    // Login phase
    static final int L_LOGIN_FINISHED = 2;

    // Configuration phase (26.3)
    static final int C_COOKIE_REQUEST = 0, C_CUSTOM_PAYLOAD = 1, C_DISCONNECT = 2, C_FINISH = 3, C_KEEP_ALIVE = 4,
            C_PING = 5, C_STORE_COOKIE = 11, C_TRANSFER = 12, C_REPORT_DETAILS = 16, C_SERVER_LINKS = 17,
            C_CLEAR_DIALOG = 18, C_SHOW_DIALOG = 19, C_CODE_OF_CONDUCT = 20;
    static final boolean[] CONFIG_DROPPED = flags(32, C_COOKIE_REQUEST, C_CUSTOM_PAYLOAD, C_DISCONNECT, C_FINISH,
            C_KEEP_ALIVE, C_PING, C_STORE_COOKIE, C_TRANSFER, C_REPORT_DETAILS, C_SERVER_LINKS, C_CLEAR_DIALOG,
            C_SHOW_DIALOG, C_CODE_OF_CONDUCT);

    // Play phase (26.3), from the vanilla data generator's packets.json report
    static final int P_BUNDLE_DELIMITER = 0, P_ADD_ENTITY = 1, P_AWARD_STATS = 3, P_BLOCK_CHANGED_ACK = 4,
            P_BLOCK_ENTITY_DATA = 6, P_BLOCK_UPDATE = 8, P_BOSS_EVENT = 9, P_CHANGE_DIFFICULTY = 10,
            P_CHUNK_BATCH_FINISHED = 11, P_CHUNK_BATCH_START = 12, P_COMMAND_SUGGESTIONS = 15, P_COMMANDS = 16,
            P_CONTAINER_CLOSE = 17, P_CONTAINER_SET_CONTENT = 18, P_CONTAINER_SET_DATA = 19,
            P_CONTAINER_SET_SLOT = 20, P_COOKIE_REQUEST = 21, P_COOLDOWN = 22, P_CUSTOM_CHAT_COMPLETIONS = 23,
            P_CUSTOM_PAYLOAD = 24, P_DEBUG_BLOCK_VALUE = 26, P_DEBUG_CHUNK_VALUE = 27, P_DEBUG_ENTITY_VALUE = 28,
            P_DEBUG_EVENT = 29, P_DEBUG_SAMPLE = 30, P_DELETE_CHAT = 31, P_DISCONNECT = 32,
            P_ENTITY_POSITION_SYNC = 35, P_FORGET_LEVEL_CHUNK = 38, P_GAME_EVENT = 39, P_GAME_RULE_VALUES = 40,
            P_GAME_TEST_HIGHLIGHT_POS = 41, P_MOUNT_SCREEN_OPEN = 42, P_INITIALIZE_BORDER = 44, P_KEEP_ALIVE = 45,
            P_LEVEL_CHUNK_WITH_LIGHT = 46, P_LIGHT_UPDATE = 49, P_LOGIN = 50, P_LOW_DISK_SPACE_WARNING = 51,
            P_MAP_ITEM_DATA = 52, P_MERCHANT_OFFERS = 53, P_MOVE_ENTITY_POS = 54, P_MOVE_ENTITY_POS_ROT = 55,
            P_MOVE_MINECART_ALONG_TRACK = 56, P_MOVE_ENTITY_ROT = 57, P_OPEN_BOOK = 59, P_OPEN_SCREEN = 60,
            P_OPEN_SIGN_EDITOR = 61, P_PING = 62, P_PONG_RESPONSE = 63, P_PLACE_GHOST_RECIPE = 64,
            P_PLAYER_ABILITIES = 65, P_PLAYER_CHAT = 66, P_PLAYER_COMBAT_END = 67, P_PLAYER_COMBAT_ENTER = 68,
            P_PLAYER_COMBAT_KILL = 69, P_PLAYER_INFO_REMOVE = 70, P_PLAYER_INFO_UPDATE = 71, P_PLAYER_POSITION = 73,
            P_RECIPE_BOOK_ADD = 75, P_RECIPE_BOOK_REMOVE = 76, P_RECIPE_BOOK_SETTINGS = 77, P_REMOVE_ENTITIES = 78,
            P_REMOVE_MOB_EFFECT = 79, P_RESET_SCORE = 80, P_RESOURCE_PACK_POP = 81, P_RESOURCE_PACK_PUSH = 82,
            P_RESPAWN = 84, P_ROTATE_HEAD = 85, P_SECTION_BLOCKS_UPDATE = 86, P_SELECT_ADVANCEMENTS_TAB = 87,
            P_SERVER_DATA = 88, P_SET_BORDER_CENTER = 90, P_SET_BORDER_LERP_SIZE = 91, P_SET_BORDER_SIZE = 92,
            P_SET_BORDER_WARNING_DELAY = 93, P_SET_BORDER_WARNING_DISTANCE = 94, P_SET_CAMERA = 95,
            P_SET_CHUNK_CACHE_CENTER = 96, P_SET_CHUNK_CACHE_RADIUS = 97, P_SET_CURSOR_ITEM = 98,
            P_SET_DEFAULT_SPAWN_POSITION = 99, P_SET_DISPLAY_OBJECTIVE = 100, P_SET_ENTITY_DATA = 101,
            P_SET_ENTITY_LINK = 102, P_SET_EQUIPMENT = 104, P_SET_EXPERIENCE = 105, P_SET_HEALTH = 106,
            P_SET_OBJECTIVE = 108, P_SET_PASSENGERS = 109, P_SET_PLAYER_INVENTORY = 110, P_SET_PLAYER_TEAM = 111,
            P_SET_SCORE = 112, P_SET_SIMULATION_DISTANCE = 113, P_SET_TIME = 115, P_START_CONFIGURATION = 120,
            P_STORE_COOKIE = 122, P_SYSTEM_CHAT = 124, P_TAB_LIST = 125, P_TAG_QUERY = 126,
            P_TELEPORT_ENTITY = 128, P_TEST_INSTANCE_BLOCK_STATUS = 129, P_TICKING_STATE = 130,
            P_TICKING_STEP = 131, P_TRANSFER = 132, P_UPDATE_ADVANCEMENTS = 133, P_UPDATE_ATTRIBUTES = 134,
            P_UPDATE_MOB_EFFECT = 135, P_UPDATE_RECIPES = 136, P_UPDATE_TAGS = 137, P_CUSTOM_REPORT_DETAILS = 139,
            P_SERVER_LINKS = 140, P_WAYPOINT = 141, P_CLEAR_DIALOG = 142, P_SHOW_DIALOG = 143;

    static boolean[] flags(int size, int... ids) {
        boolean[] result = new boolean[size];
        for (int id : ids) result[id] = true;
        return result;
    }

    enum Phase { LOGIN, CONFIGURATION, PLAY }

    static final class EntityState {
        final int id;
        final byte[] addPacket;
        final UUID uuid;
        double x, y, z;
        float yaw, pitch, headYaw;
        boolean onGround;
        final LinkedHashMap<Object, byte[]> extras = new LinkedHashMap<>();
        long unkeyedCounter;

        EntityState(int id, UUID uuid, byte[] addPacket) {
            this.id = id;
            this.uuid = uuid;
            this.addPacket = addPacket;
        }

        void putExtra(Object key, byte[] packet) {
            if (key == null) {
                key = "u" + unkeyedCounter++;
                long unkeyed = extras.keySet().stream().filter(k -> k instanceof String s && s.startsWith("u")).count();
                if (unkeyed >= MAX_UNKEYED_EXTRAS_PER_ENTITY) {
                    Iterator<Object> it = extras.keySet().iterator();
                    while (it.hasNext()) {
                        if (it.next() instanceof String s && s.startsWith("u")) { it.remove(); break; }
                    }
                }
            } else {
                extras.remove(key);
            }
            extras.put(key, packet);
        }
    }

    // Single-value entity data updates for simple serializers can be keyed by index, so that
    // high-frequency updates (flags, pose, health) replace each other instead of piling up.
    static Object singleEntityDataKey(Reader r) {
        try {
            int index = r.uint8();
            if (index == 0xFF) return null;
            int serializer = r.varInt();
            switch (serializer) {
                case 0, 8 -> r.skip(1);
                case 3 -> r.skip(4);
                case 1, 12, 14, 19, 20, 42, 43 -> r.varInt();
                case 2 -> r.varLong();
                default -> { return null; }
            }
            return r.remaining() == 1 && r.uint8() == 0xFF ? "d" + index : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    static void splitAttributes(EntityState e, Reader r, byte[] packet) {
        try {
            int count = r.varInt();
            for (int i = 0; i < count; i++) {
                int start = r.pos;
                int attribute = r.varInt();
                r.float64();
                int modifiers = r.varInt();
                for (int m = 0; m < modifiers; m++) { r.string(); r.float64(); r.varInt(); }
                ByteArrayOutputStream single = new ByteArrayOutputStream();
                writeVarInt(single, P_UPDATE_ATTRIBUTES);
                writeVarInt(single, e.id);
                writeVarInt(single, 1);
                single.write(r.data, start, r.pos - start);
                e.putExtra("attr" + attribute, single.toByteArray());
            }
        } catch (RuntimeException | IOException ex) {
            e.putExtra(null, packet);
        }
    }

    // Flashback converts signed chat to system chat when recording; mirror that with a vanilla
    // "<name> message" decoration since chat type definitions aren't resolvable offline.
    static byte[] playerChatToSystemChat(Reader r) {
        try {
            r.varInt();
            r.skip(16);
            r.varInt();
            if (r.bool()) r.skip(256);
            String content = r.string();
            r.skip(16);
            int lastSeen = r.varInt();
            for (int i = 0; i < lastSeen; i++) if (r.varInt() == 0) r.skip(256);
            byte[] unsigned = null;
            if (r.bool()) unsigned = r.nbtBytes();
            int filter = r.varInt();
            if (filter == 2) r.skip(r.varInt() * 8);
            if (r.varInt() == 0) return null;
            byte[] senderName = r.nbtBytes();

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            DataOutputStream data = new DataOutputStream(out);
            writeVarInt(out, P_SYSTEM_CHAT);
            data.writeByte(10);
            data.writeByte(8); data.writeUTF("translate"); data.writeUTF("chat.type.text");
            data.writeByte(9); data.writeUTF("with"); data.writeByte(10); data.writeInt(2);
            writeComponentAsCompoundPayload(data, senderName);
            writeComponentAsCompoundPayload(data, unsigned != null ? unsigned : stringTag(content));
            data.writeByte(0);
            data.writeBoolean(false);
            return out.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }

    static byte[] stringTag(String text) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        DataOutputStream data = new DataOutputStream(out);
        data.writeByte(8);
        data.writeUTF(text);
        return out.toByteArray();
    }

    static void writeComponentAsCompoundPayload(DataOutputStream data, byte[] tag) throws IOException {
        if (tag[0] == 10) {
            data.write(tag, 1, tag.length - 1);
        } else if (tag[0] == 8) {
            data.writeByte(8); data.writeUTF("text");
            data.write(tag, 1, tag.length - 1);
            data.writeByte(0);
        } else {
            data.writeByte(8); data.writeUTF("text"); data.writeUTF("?");
            data.writeByte(0);
        }
    }

    static long chunkKey(int x, int z) {
        return (x & 0xFFFFFFFFL) | ((z & 0xFFFFFFFFL) << 32);
    }

    static float angle(byte value) {
        return value * 360.0f / 256.0f;
    }

    static byte[] varIntBytes(int value) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(5);
        writeVarInt(out, value);
        return out.toByteArray();
    }

    static void writeVarInt(OutputStream out, int value) throws IOException {
        while ((value & ~0x7F) != 0) {
            out.write((value & 0x7F) | 0x80);
            value >>>= 7;
        }
        out.write(value);
    }

    static void writeString(OutputStream out, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        writeVarInt(out, bytes.length);
        out.write(bytes);
    }

    static int jsonInt(String json, String key) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*(-?\\d+)").matcher(json);
        return m.find() ? Integer.parseInt(m.group(1)) : -1;
    }

    static String jsonString(String json, String key) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(json);
        if (!m.find()) return null;
        String value = m.group(1).replace("\\\"", "\"").replace("\\\\", "\\").trim();
        return value.isEmpty() ? null : value;
    }

    static String jsonQuote(String value) {
        StringBuilder sb = new StringBuilder("\"");
        for (char c : value.toCharArray()) {
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                default -> {
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c)); else sb.append(c);
                }
            }
        }
        return sb.append('"').toString();
    }

    static void deleteRecursively(Path dir) throws IOException {
        try (var paths = Files.walk(dir)) {
            for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }

    static final class Reader {
        final byte[] data;
        int pos;

        Reader(byte[] data) { this.data = data; }
        Reader(byte[] data, int pos) { this.data = data; this.pos = pos; }

        int remaining() { return data.length - pos; }
        void skip(int n) {
            if (n < 0 || pos + n > data.length) throw new IndexOutOfBoundsException("skip " + n);
            pos += n;
        }
        byte int8() { return data[pos++]; }
        int uint8() { return data[pos++] & 0xFF; }
        boolean bool() { return data[pos++] != 0; }
        short int16() { return (short) ((uint8() << 8) | uint8()); }
        int int32() { return (uint8() << 24) | (uint8() << 16) | (uint8() << 8) | uint8(); }
        long int64() { return ((long) int32() << 32) | (int32() & 0xFFFFFFFFL); }
        float float32() { return Float.intBitsToFloat(int32()); }
        double float64() { return Double.longBitsToDouble(int64()); }

        int varInt() {
            int value = 0;
            for (int shift = 0; shift < 35; shift += 7) {
                int b = uint8();
                value |= (b & 0x7F) << shift;
                if ((b & 0x80) == 0) return value;
            }
            throw new IllegalStateException("VarInt too long");
        }

        long varLong() {
            long value = 0;
            for (int shift = 0; shift < 70; shift += 7) {
                int b = uint8();
                value |= (long) (b & 0x7F) << shift;
                if ((b & 0x80) == 0) return value;
            }
            throw new IllegalStateException("VarLong too long");
        }

        String string() {
            int length = varInt();
            skip(length);
            return new String(data, pos - length, length, StandardCharsets.UTF_8);
        }

        void lpVec3() {
            int lowest = uint8();
            if (lowest == 0) return;
            skip(5);
            if ((lowest & 4) != 0) varInt();
        }

        byte[] nbtBytes() {
            int start = pos;
            skipNbt(uint8());
            return Arrays.copyOfRange(data, start, pos);
        }

        void skipNbt(int type) {
            switch (type) {
                case 0 -> {}
                case 1 -> skip(1);
                case 2 -> skip(2);
                case 3, 5 -> skip(4);
                case 4, 6 -> skip(8);
                case 7 -> skip(int32());
                case 8 -> skip((uint8() << 8) | uint8());
                case 9 -> {
                    int element = uint8();
                    int count = int32();
                    for (int i = 0; i < count; i++) skipNbt(element);
                }
                case 10 -> {
                    while (true) {
                        int element = uint8();
                        if (element == 0) break;
                        skip((uint8() << 8) | uint8());
                        skipNbt(element);
                    }
                }
                case 11 -> skip(int32() * 4);
                case 12 -> skip(int32() * 8);
                default -> throw new IllegalStateException("bad NBT type " + type);
            }
        }
    }
}
