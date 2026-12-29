package io.github.b077as.summer.redis;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Where the key of a command is, and which server of a Cluster a key belongs to. The positions come from the server itself
 * ({@code COMMAND}); what it cannot say goes to any server, which then names the right one.
 */
final class Keys {
    static final int SLOTS = 16384;
    /** The command has no key: any server answers it, or only one server's part of it. */
    static final int NONE = 0;
    /** It has one, but not where this can tell. */
    static final int SOMEWHERE = -1;

    /** Commands without a key of which every server gives the same answer. */
    private static final Set<String> ANYWHERE = Set.of("ping", "echo", "time", "publish", "lolwut", "command");

    private static final int[] CRC = new int[256];

    static {
        for (int i = 0; i < 256; i++) {
            int crc = i << 8;
            for (int bit = 0; bit < 8; bit++) crc = (crc & 0x8000) != 0 ? crc << 1 ^ 0x1021 : crc << 1;
            CRC[i] = crc & 0xffff;
        }
    }

    /** The first argument that is a key, or 0; for commands with further words, as {@code object|encoding}. */
    private final Map<String, Integer> first = new HashMap<>();
    private final Set<String> movable = new HashSet<>();
    private final Set<String> groups = new HashSet<>();

    /** @param commands what {@code COMMAND} answered */
    Keys(Object commands) {
        if (!(commands instanceof List<?> list) || list.isEmpty()) throw new RedisException("Redis did not say what its commands are");
        for (Object command : list) add(command, true);
    }

    private void add(Object entry, boolean top) {
        if (!(entry instanceof List<?> parts) || parts.size() < 4 || !(parts.get(3) instanceof Long position)) return;
        String name = String.valueOf(parts.getFirst()).toLowerCase(Locale.ROOT);
        first.put(name, (int) Math.max(0, Math.min(position, 100)));
        if (parts.get(2) instanceof List<?> flags && flags.contains("movablekeys")) movable.add(name);
        if (top && parts.size() > 9 && parts.get(9) instanceof List<?> under && !under.isEmpty()) {
            groups.add(name);
            for (Object each : under) add(each, false);
        }
    }

    private String name(Object[] command) {
        String name = Command.word(command[0]).toLowerCase(Locale.ROOT);
        return command.length > 1 && groups.contains(name) ? name + "|" + Command.word(command[1]).toLowerCase(Locale.ROOT) : name;
    }

    /** Which argument of the command is its first key, {@link #NONE} or {@link #SOMEWHERE}. */
    int key(Object[] command) {
        String name = name(command);
        int at = switch (name) {
            case "eval", "evalsha", "eval_ro", "evalsha_ro", "fcall", "fcall_ro" -> counted(command, 2);
            case "zunion", "zinter", "zdiff", "sintercard", "zintercard", "zmpop", "lmpop", "msetex" -> counted(command, 1);
            case "xread", "xreadgroup" -> streams(command);
            default -> {
                Integer known = first.get(name);
                if (known == null) yield SOMEWHERE;     // the server says what is wrong with it
                yield known != 0 ? known : movable.contains(name) ? SOMEWHERE : NONE;
            }
        };
        return at < command.length ? at : SOMEWHERE;
    }

    /** For commands that say how many keys follow. */
    private static int counted(Object[] command, int number) {
        if (command.length <= number) return SOMEWHERE;
        return "0".equals(String.valueOf(command[number])) ? NONE : number + 1;
    }

    private static int streams(Object[] command) {
        for (int i = 1; i < command.length - 1; i++) if (String.valueOf(command[i]).equalsIgnoreCase("STREAMS")) return i + 1;
        return SOMEWHERE;
    }

    /** Refuses what a user asks for and would get only one server's share of. */
    void whole(Object[] command) {
        String name = name(command);
        if (key(command) != NONE || ANYWHERE.contains(name) || name.startsWith("command|")) return;
        String shown = Command.word(command[0]).toUpperCase(Locale.ROOT);
        throw new IllegalArgumentException(shown + " has no key, so in a Redis Cluster only one of its servers would get it, and the answer would be a part of the truth");
    }

    /** Which of the 16384 slots a key is in. With {@code {...}} in it, only what is between the braces counts. */
    static int slot(byte[] key) {
        int from = 0;
        int to = key.length;
        for (int i = 0; i < key.length; i++) {
            if (key[i] != '{') continue;
            for (int end = i + 1; end < key.length; end++) {
                if (key[end] != '}') continue;
                if (end > i + 1) {      // {} counts as any other two characters
                    from = i + 1;
                    to = end;
                }
                break;
            }
            break;
        }
        int crc = 0;
        for (int i = from; i < to; i++) crc = (crc << 8 ^ CRC[(crc >>> 8 ^ key[i]) & 0xff]) & 0xffff;
        return crc % SLOTS;
    }
}
