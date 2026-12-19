package com.morsen.ts3xclient.protocol;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/** TS6 STREAM_P2P full-client commands. Values are unescaped; ts3j escapes them once. */
public final class TeamSpeakStreams {
    public static final int MAX_COMMAND_BYTES = 9150;
    public static final int VIEWER_LIMIT = 4;
    public static final int UNKNOWN_VIEWERS = -1;
    private TeamSpeakStreams() { }

    public static final class Command {
        public final String name;
        public final Map<String, String> parameters;
        private Command(String name, String... pairs) {
            this.name = name;
            Map<String, String> values = new LinkedHashMap<>();
            for (int i = 0; i < pairs.length; i += 2) values.put(pairs[i], pairs[i + 1]);
            this.parameters = Collections.unmodifiableMap(values);
            StringBuilder wire = new StringBuilder(name);
            values.forEach((key, value) -> wire.append(' ').append(key).append('=').append(escape(value)));
            if (wire.toString().getBytes(StandardCharsets.UTF_8).length > MAX_COMMAND_BYTES)
                throw new IllegalArgumentException("Stream signalling exceeds the server command limit");
        }
    }

    public static Command setup(String name) {
        return setup(name, ScreenShareOptions.DEFAULT);
    }
    public static Command setup(String name, ScreenShareOptions options) {
        // TS6 announces bitrate in kbit/s (16-bit field); RTP parameters use bit/s.
        // See VoelinClient docs/protocol-notes/ts6-streaming.md, server beta13.1.
        return new Command("setupstream", "name", name, "type", "2",
                "bitrate", Integer.toString(options.videoBitrateBps / 1000),
                "accessibility", "1", "mode", "1", "viewer_limit", Integer.toString(VIEWER_LIMIT),
                "audio", options.captureAudio ? "1" : "0");
    }
    public static Command info(int publisher) {
        return new Command("requeststreaminfo", "clid", client(publisher));
    }
    public static Command join(String id, int publisher, boolean leave) {
        return new Command("joinstreamrequest", "id", id(id), "clid", client(publisher),
                "msg", "", "is_remove", leave ? "1" : "0");
    }
    public static Command respond(String id, int viewer, String offer, boolean accept) {
        return new Command("respondjoinstreamrequest", "id", id(id), "clid", client(viewer),
                "msg", "", "offer", offer, "decision", accept ? "1" : "0");
    }
    public static Command signal(String id, int peer, String json) {
        return new Command("streamsignaling", "id", id(id), "clid", client(peer), "json", json);
    }
    public static Command stop(Info owned, int ownClientId) {
        if (owned.publisher != ownClientId) throw new IllegalArgumentException("Cannot stop another client's stream");
        return new Command("stopstream", "id", id(owned.id), "reason", "0");
    }
    private static String id(String id) {
        if (id == null || id.isEmpty() || id.length() > 256) throw new IllegalArgumentException("Invalid stream ID");
        return id;
    }
    private static String client(int id) {
        if (id <= 0 || id > 65535) throw new IllegalArgumentException("Invalid stream client");
        return Integer.toString(id);
    }
    private static String escape(String s) {
        return s.replace("\\", "\\\\").replace("/", "\\/").replace(" ", "\\s")
                .replace("|", "\\p").replace("\n", "\\n").replace("\r", "\\r")
                .replace("\t", "\\t").replace("\u000b", "\\v").replace("\f", "\\f");
    }

    public static final class Info {
        public final String id, name;
        public final int publisher, mode;
        public final boolean audio;
        /** Server-reported snapshot; -1 means the server did not supply a count. */
        public final int viewers;
        public Info(String id, int publisher, String name, int mode, boolean audio) {
            this(id, publisher, name, mode, audio, UNKNOWN_VIEWERS);
        }
        public Info(String id, int publisher, String name, int mode, boolean audio, int viewers) {
            this.id = id(id); this.publisher = publisher; this.name = name;
            this.mode = mode; this.audio = audio;
            this.viewers = viewers >= 0 && viewers <= 65535 ? viewers : UNKNOWN_VIEWERS;
        }
        public Info withViewers(int viewers) {
            return this.viewers == viewers ? this : new Info(id, publisher, name, mode, audio, viewers);
        }
        public static Info parse(Map<String, String> p) {
            try {
                int client = Integer.parseInt(p.getOrDefault("clid", "0"));
                if (client <= 0 || client > 65535) return null;
                int viewers = UNKNOWN_VIEWERS;
                try { viewers = Integer.parseInt(p.getOrDefault("viewer", "-1")); }
                catch (NumberFormatException ignored) { /* Missing/invalid counts are not zero. */ }
                return new Info(p.get("id"), client, p.getOrDefault("name", ""),
                        Integer.parseInt(p.getOrDefault("mode", "1")), "1".equals(p.get("audio")), viewers);
            } catch (IllegalArgumentException e) { return null; }
        }
        @Override public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof Info)) return false;
            Info that = (Info) other;
            return publisher == that.publisher && mode == that.mode && audio == that.audio &&
                    viewers == that.viewers && id.equals(that.id) && Objects.equals(name, that.name);
        }
        @Override public int hashCode() {
            return Objects.hash(id, publisher, name, mode, audio, viewers);
        }
    }

    /** Event-thread confined. Tombstones prevent a late info reply resurrecting a stopped stream. */
    public static final class Directory {
        private final Map<String, Info> streams = new LinkedHashMap<>();
        private final Map<String, Boolean> stopped = new LinkedHashMap<>();
        // A snapshot contains a count, not the identities of its viewers. Deduplicate
        // join/leave notifications between snapshots, then reconcile with the next count.
        private final Map<String, Map<Integer, Boolean>> viewerEvents = new LinkedHashMap<>();
        public boolean put(Info stream) {
            return put(stream, false);
        }
        public boolean put(Info stream, boolean justStarted) {
            if (stream == null || stopped.containsKey(stream.id)) return false;
            Info previous = streams.get(stream.id);
            if (previous == null && streams.size() >= 256) return false;
            if (previous != null && previous.publisher != stream.publisher) return false;
            if (stream.viewers != UNKNOWN_VIEWERS) {
                viewerEvents.remove(stream.id);
            } else if (previous != null) {
                stream = stream.withViewers(previous.viewers);
            } else if (justStarted) {
                stream = stream.withViewers(0);
            }
            streams.put(stream.id, stream); return true;
        }
        public boolean viewerChanged(String id, int client, boolean joined) {
            Info stream = streams.get(id);
            if (stream == null || client <= 0 || client > 65535 || client == stream.publisher) return false;
            Map<Integer, Boolean> events = viewerEvents.computeIfAbsent(id, key -> new LinkedHashMap<>());
            Boolean previous = events.put(client, joined);
            if (events.size() > 1024) events.remove(events.keySet().iterator().next());
            if (previous != null && previous == joined) return false;
            if (stream.viewers == UNKNOWN_VIEWERS) return false;
            int next = Math.max(0, Math.min(65535, stream.viewers + (joined ? 1 : -1)));
            if (next == stream.viewers) return false;
            streams.put(id, stream.withViewers(next));
            return true;
        }
        public void stop(String id) {
            streams.remove(id); viewerEvents.remove(id); stopped.put(id, true);
            if (stopped.size() > 256) stopped.remove(stopped.keySet().iterator().next());
        }
        public Map<String, Info> snapshot() { return new LinkedHashMap<>(streams); }
        public void clear() { streams.clear(); stopped.clear(); viewerEvents.clear(); }
    }
}
