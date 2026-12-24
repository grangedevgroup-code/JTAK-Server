package org.jtak.util;

/** Formats host names and addresses for use in URLs. */
public final class Hosts {
    private static final java.util.regex.Pattern NAME_OR_ADDRESS = java.util.regex.Pattern.compile("[A-Za-z0-9.\\-:]{1,253}");
    private static final java.util.regex.Pattern DNS_NAME = java.util.regex.Pattern.compile("[A-Za-z0-9.\\-]{1,253}");

    /** The error for a host that fails isNameOrAddress. */
    public static final String INVALID = "the host must be a name or IP address of up to 253 characters, using only"
            + " letters, digits, dots, hyphens and the colons of an IPv6 address";

    /** The error for a host that fails isDnsName. */
    public static final String INVALID_DNS = "the host must be a name or IPv4 address of up to 253 characters, using"
            + " only letters, digits, dots and hyphens";

    private Hosts() {
    }

    /** Whether the text is a host name or an IPv4 or IPv6 address. */
    public static boolean isNameOrAddress(String host) {
        return NAME_OR_ADDRESS.matcher(host).matches();
    }

    /** Whether the text is a host name or an IPv4 address. */
    public static boolean isDnsName(String host) {
        return DNS_NAME.matcher(host).matches();
    }

    /** The host as it goes in a URL, with an IPv6 address wrapped in brackets. */
    public static String forUrl(String host) {
        if (host.contains(":") && !host.startsWith("[")) {
            return "[" + host + "]";
        }
        return host;
    }

    /** The address and port of the other end of a connection, or an empty text when it is not connected. */
    public static String remoteOf(java.net.Socket socket) {
        java.net.SocketAddress at = socket.getRemoteSocketAddress();
        return at == null ? "" : at.toString().replaceFirst("^/", "");
    }
}
