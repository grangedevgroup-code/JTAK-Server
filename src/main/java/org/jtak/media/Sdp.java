package org.jtak.media;

import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Session descriptions (RFC 8866) as RTSP publishers send them and players read them. */
public final class Sdp {
    private Sdp() {
    }

    /** One media section of a description. */
    public static final class Track {
        public String media = "";
        public int payloadType;
        public String codec = "";
        public int clockRate;
        public int channels;
        public final Map<String, String> fmtp = new LinkedHashMap<>();
        public String control = "";
        public final List<String> lines = new ArrayList<>();

        /** The H.264 sequence and picture parameter sets from sprop-parameter-sets, either may be null. */
        public byte[][] h264Params() {
            byte[] sps = null;
            byte[] pps = null;
            for (String p : fmtp.getOrDefault("sprop-parameter-sets", "").split(",")) {
                byte[] data;
                try {
                    data = Base64.getDecoder().decode(p.strip());
                } catch (IllegalArgumentException e) {
                    continue;
                }
                if (data.length == 0) {
                    continue;
                }
                switch (data[0] & 0x1f) {
                    case 7 -> sps = data;
                    case 8 -> pps = data;
                    default -> {
                    }
                }
            }
            return new byte[][] {sps, pps};
        }
    }

    /** A stream's name and its tracks. */
    public static final class Description {
        public String name = "";
        public final List<Track> tracks = new ArrayList<>();

        /** The description a player receives, with track controls numbered from zero. */
        public byte[] marshal(String streamName) {
            StringBuilder b = new StringBuilder("v=0\r\no=- 0 0 IN IP4 127.0.0.1\r\n");
            String n = streamName != null && !streamName.isEmpty() ? streamName : !name.isEmpty() ? name : "Stream";
            b.append("s=").append(n.replace('\r', ' ').replace('\n', ' ')).append("\r\n");
            b.append("c=IN IP4 0.0.0.0\r\nt=0 0\r\na=control:*\r\n");
            for (int i = 0; i < tracks.size(); i++) {
                Track t = tracks.get(i);
                b.append("m=").append(t.media).append(" 0 RTP/AVP ").append(t.payloadType).append("\r\n");
                for (String l : t.lines) {
                    if (!l.startsWith("a=control:") && !l.startsWith("a=range")) {
                        b.append(l).append("\r\n");
                    }
                }
                b.append("a=control:trackID=").append(i).append("\r\n");
            }
            return b.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    public static Description parse(byte[] body) {
        Description d = new Description();
        Track cur = null;
        for (String raw : new String(body, java.nio.charset.StandardCharsets.UTF_8).replace("\r\n", "\n").split("\n")) {
            String line = raw.strip();
            if (line.length() < 2 || line.charAt(1) != '=') {
                continue;
            }
            char key = line.charAt(0);
            String val = line.substring(2);
            if (key == 's' && cur == null) {
                d.name = val;
            } else if (key == 'm') {
                String[] f = val.trim().split("\\s+");
                if (f.length < 4) {
                    throw new IllegalArgumentException("bad media line " + line);
                }
                int pt;
                try {
                    pt = Integer.parseInt(f[3]);
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException("bad payload type in " + line);
                }
                if (pt < 0 || pt > 127) {
                    throw new IllegalArgumentException("bad payload type in " + line);
                }
                cur = new Track();
                cur.media = f[0];
                cur.payloadType = pt;
                d.tracks.add(cur);
            } else if (cur == null || key == 'c') {
                continue;
            } else if (key == 'a' && val.startsWith("control:")) {
                cur.control = val.substring(8);
            } else if (key == 'a' && val.startsWith("rtpmap:")) {
                String[] f = val.substring(7).trim().split("\\s+");
                if (f.length == 2) {
                    String[] parts = f[1].split("/");
                    cur.codec = parts[0].toUpperCase(Locale.ROOT);
                    cur.clockRate = parts.length > 1 ? parseInt(parts[1]) : 0;
                    cur.channels = parts.length > 2 ? parseInt(parts[2]) : 0;
                }
                cur.lines.add(line);
            } else if (key == 'a' && val.startsWith("fmtp:")) {
                String rest = val.substring(5);
                int sp = rest.indexOf(' ');
                if (sp >= 0) {
                    for (String kv : rest.substring(sp + 1).split(";")) {
                        String[] p = kv.strip().split("=", 2);
                        if (!p[0].isEmpty()) {
                            cur.fmtp.put(p[0].toLowerCase(Locale.ROOT), p.length > 1 ? p[1] : "");
                        }
                    }
                }
                cur.lines.add(line);
            } else {
                cur.lines.add(line);
            }
        }
        if (d.tracks.isEmpty()) {
            throw new IllegalArgumentException("the description has no media");
        }
        for (Track t : d.tracks) {
            if (t.clockRate == 0) {
                t.clockRate = t.payloadType == 0 || t.payloadType == 8 || t.payloadType == 9 ? 8000 : 90000;
            }
            if (t.codec.isEmpty()) {
                t.codec = switch (t.payloadType) {
                    case 0 -> "PCMU";
                    case 8 -> "PCMA";
                    case 14 -> "MPA";
                    case 26 -> "JPEG";
                    case 32 -> "MPV";
                    case 33 -> "MP2T";
                    default -> "";
                };
            }
        }
        return d;
    }

    private static int parseInt(String s) {
        try {
            return Integer.parseInt(s.strip());
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
