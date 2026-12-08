import com.sun.net.httpserver.HttpServer;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

/** A test server plugin that answers every request with what the server passed to it. */
public class Echo {
    public static void main(String[] args) throws Exception {
        String addr = System.getenv("JTAK_PLUGIN_HTTP");
        int port = Integer.parseInt(addr.substring(addr.lastIndexOf(':') + 1));
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        s.createContext("/", x -> {
            String body = "path=" + x.getRequestURI()
                    + " user=" + x.getRequestHeaders().getFirst("X-JTAK-User")
                    + " base=" + x.getRequestHeaders().getFirst("X-JTAK-Base")
                    + " cookie=" + (x.getRequestHeaders().getFirst("Cookie") != null)
                    + " auth=" + (x.getRequestHeaders().getFirst("Authorization") != null)
                    + " token=" + !System.getenv("JTAK_TOKEN").isEmpty()
                    + " alias=" + System.getenv("JTAK_TOKEN").equals(System.getenv("GOLANGTAKSERVER_TOKEN"))
                    + " settings=" + System.getenv("JTAK_PLUGIN_SETTINGS");
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            x.getResponseHeaders().add("Set-Cookie", "jtak-session=stolen");
            x.sendResponseHeaders(200, b.length);
            x.getResponseBody().write(b);
            x.close();
        });
        s.start();
        System.out.println("echo ready on " + addr);
    }
}
