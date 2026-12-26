package org.jtak.voice;

/** The message types, field numbers, permissions and limits of the Mumble protocol. */
final class MumbleProtocol {
    private MumbleProtocol() {
    }

    static final int VERSION = 0;
    static final int UDP_TUNNEL = 1;
    static final int AUTHENTICATE = 2;
    static final int PING = 3;
    static final int REJECT = 4;
    static final int SERVER_SYNC = 5;
    static final int CHANNEL_REMOVE = 6;
    static final int CHANNEL_STATE = 7;
    static final int USER_REMOVE = 8;
    static final int USER_STATE = 9;
    static final int BAN_LIST = 10;
    static final int TEXT_MESSAGE = 11;
    static final int PERMISSION_DENIED = 12;
    static final int ACL = 13;
    static final int QUERY_USERS = 14;
    static final int CRYPT_SETUP = 15;
    static final int CONTEXT_ACTION = 17;
    static final int USER_LIST = 18;
    static final int VOICE_TARGET = 19;
    static final int PERMISSION_QUERY = 20;
    static final int CODEC_VERSION = 21;
    static final int USER_STATS = 22;
    static final int REQUEST_BLOB = 23;
    static final int SERVER_CONFIG = 24;

    static final long P_WRITE = 0x1;
    static final long P_TRAVERSE = 0x2;
    static final long P_ENTER = 0x4;
    static final long P_SPEAK = 0x8;
    static final long P_MUTE_DEAFEN = 0x10;
    static final long P_MOVE = 0x20;
    static final long P_WHISPER = 0x100;
    static final long P_TEXT = 0x200;
    static final long P_LISTEN = 0x800;
    static final long P_KICK = 0x10000;
    static final long USER_PERMS = P_TRAVERSE | P_ENTER | P_SPEAK | P_WHISPER | P_TEXT | P_LISTEN;
    static final long ADMIN_PERMS = USER_PERMS | P_WRITE | P_MUTE_DEAFEN | P_MOVE | P_KICK;

    static final int MAX_MESSAGE_BYTES = 8 << 20;
    // Whoever has not signed in yet has nothing long to say.
    static final int MAX_SIGN_IN_MESSAGE_BYTES = 64 << 10;
    // A Mumble client keeps its voice packets below 1024 bytes.
    static final int MAX_VOICE_BYTES = 2048;
    static final int MAX_TEXT_CHARS = 5000;
    static final int MAX_IMAGE_TEXT_CHARS = 131072;
    static final int MAX_COMMENT_CHARS = 5000;
    static final int MAX_BANDWIDTH_BPS = 558000;
    static final int SERVER_VERSION = 1 << 16 | 4 << 8;

    // Field numbers of the Mumble protocol messages, one class per message.
    static final class UserState {
        private UserState() {
        }

        static final int SESSION = 1;
        static final int ACTOR = 2;
        static final int NAME = 3;
        static final int CHANNEL = 5;
        static final int MUTE = 6;
        static final int DEAF = 7;
        static final int SELF_MUTE = 9;
        static final int SELF_DEAF = 10;
        static final int COMMENT = 14;
        static final int LISTEN_ADD = 21;
        static final int LISTEN_REMOVE = 22;
    }

    static final class UserRemove {
        private UserRemove() {
        }

        static final int SESSION = 1;
        static final int ACTOR = 2;
        static final int REASON = 3;
    }

    static final class ChannelRemove {
        private ChannelRemove() {
        }

        static final int CHANNEL = 1;
    }

    static final class ChannelState {
        private ChannelState() {
        }

        static final int CHANNEL = 1;
        static final int PARENT = 2;
        static final int NAME = 3;
        static final int DESCRIPTION = 5;
        static final int POSITION = 9;
        static final int ENTER_RESTRICTED = 12;
        static final int CAN_ENTER = 13;
    }

    static final class Version {
        private Version() {
        }

        static final int V1 = 1;
        static final int RELEASE = 2;
        static final int OS = 3;
        static final int OS_VERSION = 4;
        static final int V2 = 5;
    }

    static final class Ping {
        private Ping() {
        }

        static final int TIMESTAMP = 1;
        static final int GOOD = 2;
        static final int LATE = 3;
        static final int LOST = 4;
        static final int RESYNC = 5;
    }

    static final class Authenticate {
        private Authenticate() {
        }

        static final int USERNAME = 1;
        static final int PASSWORD = 2;
        static final int OPUS = 5;
    }

    static final class Reject {
        private Reject() {
        }

        static final int TYPE = 1;
        static final int REASON = 2;
    }

    static final class CryptSetup {
        private CryptSetup() {
        }

        static final int KEY = 1;
        static final int CLIENT_NONCE = 2;
        static final int SERVER_NONCE = 3;
    }

    static final class CodecVersion {
        private CodecVersion() {
        }

        static final int ALPHA = 1;
        static final int BETA = 2;
        static final int PREFER_ALPHA = 3;
        static final int OPUS = 4;
    }

    static final class ServerSync {
        private ServerSync() {
        }

        static final int SESSION = 1;
        static final int MAX_BANDWIDTH = 2;
        static final int WELCOME = 3;
        static final int PERMISSIONS = 4;
    }

    static final class ServerConfig {
        private ServerConfig() {
        }

        static final int MAX_BANDWIDTH = 1;
        static final int WELCOME = 2;
        static final int ALLOW_HTML = 3;
        static final int MESSAGE_LENGTH = 4;
        static final int IMAGE_MESSAGE_LENGTH = 5;
        static final int MAX_USERS = 6;
        static final int RECORDING_ALLOWED = 7;
    }

    static final class PermissionQuery {
        private PermissionQuery() {
        }

        static final int CHANNEL = 1;
        static final int PERMISSIONS = 2;
    }

    static final class UserStats {
        private UserStats() {
        }

        static final int SESSION = 1;
        static final int ONLINE_SECONDS = 16;
        static final int IDLE_SECONDS = 17;
        static final int OPUS = 19;
    }

    static final class RequestBlob {
        private RequestBlob() {
        }

        static final int USER_COMMENT = 2;
        static final int CHANNEL_DESCRIPTION = 3;
    }

    static final class PermissionDenied {
        private PermissionDenied() {
        }

        static final int PERMISSION = 1;
        static final int CHANNEL = 2;
        static final int SESSION = 3;
        static final int REASON = 4;
        static final int TYPE = 5;
    }

    static final class VoiceTarget {
        private VoiceTarget() {
        }

        static final int ID = 1;
        static final int TARGETS = 2;
    }

    static final class TargetField {
        private TargetField() {
        }

        static final int SESSION = 1;
        static final int CHANNEL = 2;
        static final int CHILDREN = 5;
    }

    static final class TextMessage {
        private TextMessage() {
        }

        static final int ACTOR = 1;
        static final int SESSION = 2;
        static final int CHANNEL = 3;
        static final int TREE = 4;
        static final int MESSAGE = 5;
    }

    // Why a client was refused at sign-in.
    static final class RejectType {
        private RejectType() {
        }

        static final int INVALID_USERNAME = 2;
        static final int WRONG_PASSWORD = 3;
        static final int SERVER_FULL = 6;
    }

    // Why a request was denied.
    static final class DenyType {
        private DenyType() {
        }

        static final int PERMISSION = 1;
        static final int TEXT_TOO_LONG = 4;
    }

    // The codec id clients expect for the CELT alpha bitstream, and version 1.4.0 in the newer version format.
    static final long CELT_ALPHA_BITSTREAM = -2147483637L;
    static final long SERVER_VERSION_V2 = 1L << 48 | 4L << 32;
}
