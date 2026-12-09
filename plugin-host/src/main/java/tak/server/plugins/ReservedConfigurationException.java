package tak.server.plugins;

/** Thrown when a plugin configuration uses a key the server keeps for itself. */
public class ReservedConfigurationException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public ReservedConfigurationException(String keyword) {
        super("'" + keyword + "' is reserved for the server and cannot be used in a plugin configuration.");
    }
}
