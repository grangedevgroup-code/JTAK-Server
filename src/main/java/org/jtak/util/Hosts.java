package org.jtak.util;

import java.io.IOException;
import java.net.InetAddress;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Host names and addresses: this computer's own name, and names formatted for use in URLs. */
public final class Hosts {
    private static final Logger LOG = Logger.getLogger(Hosts.class.getName());
    private static final java.util.regex.Pattern NAME_OR_ADDRESS = java.util.regex.Pattern.compile("[A-Za-z0-9.\\-:]{1,253}");
    private static final java.util.regex.Pattern DNS_NAME = java.util.regex.Pattern.compile("[A-Za-z0-9.\\-]{1,253}");

    /** The error for a host that fails isNameOrAddress. */
    public static final String INVALID = "the host must be a name or IP address of up to 253 characters, using only"
            + " letters, digits, dots, hyphens and the colons of an IPv6 address";

    /** The error for a host that fails isDnsName. */
    public static final String INVALID_DNS = "the host must be a name or IPv4 address of up to 253 characters, using"
            + " only letters, digits, dots and hyphens";

    private static final int IPV6_NETWORK_BYTES = 8;

    private Hosts() {
    }

    /** The name of this computer, or an empty text when it leads to no address. */
    public static String ownName() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (IOException e) {
            LOG.log(Level.FINE, "the name of this computer leads to no address", e);
            return "";
        }
    }

    /** Whether the text is a host name or an IPv4 or IPv6 address. */
    public static boolean isNameOrAddress(String host) {
        return NAME_OR_ADDRESS.matcher(host).matches();
    }

    /** Whether the text is a host name or an IPv4 address. */
    public static boolean isDnsName(String host) {
        return DNS_NAME.matcher(host).matches();
    }

    /** Whether the host only leads back to the computer that uses it. */
    public static boolean isLoopback(String host) {
        return host.equalsIgnoreCase("localhost") || host.startsWith("127.") || host.equals("::1");
    }

    /** A host in the one form it can be compared in, since an IPv6 address has several spellings. */
    public static String comparable(String host) {
        String lower = host.strip().toLowerCase(java.util.Locale.ROOT);
        if (!lower.contains(":")) {
            return lower;
        }
        try {
            return java.net.InetAddress.getByName(lower).getHostAddress();
        } catch (java.net.UnknownHostException e) {
            return lower;
        }
    }

    /** The IPv6 network an address belongs to, since one computer can use every address in it, or any other address as it is. */
    public static String networkOf(String address) {
        if (!address.contains(":")) {
            return address;
        }
        try {
            byte[] bytes = java.net.InetAddress.getByName(address).getAddress();
            return java.util.HexFormat.of().formatHex(bytes, 0, Math.min(bytes.length, IPV6_NETWORK_BYTES));
        } catch (java.net.UnknownHostException e) {
            return address;
        }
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
