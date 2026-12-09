package org.jtak.fed;

import org.jtak.proto.Wire;

import java.util.ArrayList;
import java.util.List;

/** The federation v2 control messages from fig.proto, besides FederatedEvent. */
public final class FigProto {
    public static final int HUB_SERVER = 0;
    public static final int HUB_CLIENT = 1;
    public static final int TAK_SERVER = 2;
    public static final int TAK_CLIENT = 3;
    public static final int SERVING = 1;
    public static final int NOT_SERVING = 2;

    private FigProto() {
    }

    /** Who a server is, sent in getIdentity answers and subscriptions. */
    public record Identity(String name, String uid, String description, int type, String serverId) {
    }

    /** A subscription opening a stream, with the subscriber's identity. */
    public record Subscription(Identity identity, String filter, String version) {
    }

    /** A blob, used here to carry a DER certificate. */
    public record Blob(int type, byte[] data, String filename) {
    }

    private static Wire.Writer identity(Identity id) {
        Wire.Writer w = new Wire.Writer();
        w.str(1, id.name());
        w.str(2, id.uid());
        w.str(3, id.description());
        w.uint(4, id.type());
        w.str(5, id.serverId());
        return w;
    }

    public static byte[] encodeIdentity(Identity id) {
        return identity(id).toByteArray();
    }

    public static Identity decodeIdentity(byte[] b) {
        String name = "";
        String uid = "";
        String desc = "";
        String server = "";
        int type = 0;
        Wire.Reader r = new Wire.Reader(b);
        while (r.next()) {
            switch (r.field) {
                case 1 -> name = r.string();
                case 2 -> uid = r.string();
                case 3 -> desc = r.string();
                case 4 -> type = (int) r.varint();
                case 5 -> server = r.string();
                default -> r.skip();
            }
        }
        return new Identity(name, uid, desc, type, server);
    }

    /** A subscription with this identity and a TakServerVersion naming this server's release. */
    public static byte[] encodeSubscription(Identity id, String version) {
        Wire.Writer w = new Wire.Writer();
        w.msg(1, identity(id));
        if (version != null) {
            Wire.Writer v = new Wire.Writer();
            v.uint(1, 5);
            v.uint(2, 4);
            v.uint(3, 0);
            v.str(4, "jtak");
            v.str(5, version);
            w.msg(3, v);
        }
        return w.toByteArray();
    }

    public static Subscription decodeSubscription(byte[] b) {
        Identity id = new Identity("", "", "", 0, "");
        String filter = "";
        String version = "";
        Wire.Reader r = new Wire.Reader(b);
        while (r.next()) {
            switch (r.field) {
                case 1 -> id = decodeIdentity(r.bytes());
                case 2 -> filter = r.string();
                case 3 -> {
                    Wire.Reader v = r.sub();
                    long[] n = new long[3];
                    String variant = "";
                    while (v.next()) {
                        switch (v.field) {
                            case 1, 2, 3 -> n[v.field - 1] = v.varint();
                            case 5 -> variant = v.string();
                            default -> v.skip();
                        }
                    }
                    version = n[0] + "." + n[1] + "." + n[2] + (variant.isEmpty() ? "" : " " + variant);
                }
                default -> r.skip();
            }
        }
        return new Subscription(id, filter, version);
    }

    public static byte[] encodeHealth(int status) {
        return new Wire.Writer().uint(1, status).toByteArray();
    }

    public static int decodeHealth(byte[] b) {
        Wire.Reader r = new Wire.Reader(b);
        int st = 0;
        while (r.next()) {
            if (r.field == 1) {
                st = (int) r.varint();
            } else {
                r.skip();
            }
        }
        return st;
    }

    public static byte[] encodeGroups(List<String> groups) {
        Wire.Writer w = new Wire.Writer();
        for (String g : groups) {
            w.str(2, g);
        }
        return w.toByteArray();
    }

    /** A groups message that only says the stream is serving, which official clients wait for before sending events. */
    public static byte[] encodeGroupsServing() {
        return new Wire.Writer().msg(1, new Wire.Writer().uint(1, SERVING)).toByteArray();
    }

    public static List<String> decodeGroups(byte[] b) {
        List<String> out = new ArrayList<>();
        Wire.Reader r = new Wire.Reader(b);
        while (r.next()) {
            if (r.field == 2) {
                out.add(r.string());
            } else {
                r.skip();
            }
        }
        return out;
    }

    public static byte[] encodeBlob(Blob blob) {
        Wire.Writer w = new Wire.Writer();
        w.uint(1, blob.type());
        if (blob.data() != null && blob.data().length > 0) {
            w.bytes(2, blob.data());
        }
        w.str(3, blob.filename());
        return w.toByteArray();
    }

    public static Blob decodeBlob(byte[] b) {
        int type = 0;
        byte[] data = new byte[0];
        String name = "";
        Wire.Reader r = new Wire.Reader(b);
        while (r.next()) {
            switch (r.field) {
                case 1 -> type = (int) r.varint();
                case 2 -> data = r.bytes();
                case 3 -> name = r.string();
                default -> r.skip();
            }
        }
        return new Blob(type, data, name);
    }

    /** A ROL program with its files, groups, provenance and hop counts. */
    public record Rol(String program, List<Blob> payload, List<String> groups, List<FedProto.Provenance> provenance,
            long maxHops, long currentHops) {
    }

    public static byte[] encodeRol(Rol r) {
        Wire.Writer w = new Wire.Writer();
        w.str(1, r.program());
        for (Blob b : r.payload()) {
            w.bytes(2, encodeBlob(b));
        }
        for (String g : r.groups()) {
            w.str(3, g);
        }
        for (FedProto.Provenance p : r.provenance()) {
            w.msg(4, new Wire.Writer().str(1, p.serverId()).str(2, p.serverName()));
        }
        if (r.maxHops() > 0 || r.currentHops() > 0) {
            w.msg(5, new Wire.Writer().uint(1, r.maxHops()).uint(2, r.currentHops()));
        }
        return w.toByteArray();
    }

    public static Rol decodeRol(byte[] b) {
        String program = "";
        List<Blob> payload = new ArrayList<>();
        List<String> groups = new ArrayList<>();
        List<FedProto.Provenance> prov = new ArrayList<>();
        long maxHops = 0;
        long current = 0;
        Wire.Reader r = new Wire.Reader(b);
        while (r.next()) {
            switch (r.field) {
                case 1 -> program = r.string();
                case 2 -> payload.add(decodeBlob(r.bytes()));
                case 3 -> groups.add(r.string());
                case 4 -> {
                    Wire.Reader p = r.sub();
                    String id = "";
                    String name = "";
                    while (p.next()) {
                        switch (p.field) {
                            case 1 -> id = p.string();
                            case 2 -> name = p.string();
                            default -> p.skip();
                        }
                    }
                    prov.add(new FedProto.Provenance(id, name));
                }
                case 5 -> {
                    Wire.Reader h = r.sub();
                    while (h.next()) {
                        switch (h.field) {
                            case 1 -> maxHops = h.varint();
                            case 2 -> current = h.varint();
                            default -> h.skip();
                        }
                    }
                }
                default -> r.skip();
            }
        }
        return new Rol(program, payload, groups, prov, maxHops, current);
    }

    public static byte[] encodeToken(String token) {
        return new Wire.Writer().str(1, token).toByteArray();
    }

    public static String decodeToken(byte[] b) {
        Wire.Reader r = new Wire.Reader(b);
        String t = "";
        while (r.next()) {
            if (r.field == 1) {
                t = r.string();
            } else {
                r.skip();
            }
        }
        return t;
    }
}
