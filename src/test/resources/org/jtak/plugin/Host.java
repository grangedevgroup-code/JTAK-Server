import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

/** A test plugin that claims to host one official plugin, named after its first argument. */
public class Host {
    public static void main(String[] args) throws Exception {
        String addr = System.getenv("JTAK_PLUGIN_HTTP");
        String name = args[0];
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", Integer.parseInt(addr.substring(addr.lastIndexOf(':') + 1))), 0);
        s.createContext("/", x -> answer(x, 200, name + " got " + x.getRequestMethod() + " " + x.getRequestURI() + " "
                + new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
        s.createContext("/drop", HttpExchange::close);
        s.createContext("/headers", x -> {
            x.getResponseHeaders().add("X-Frame-Options", "DENY");
            x.getResponseHeaders().add("Set-Cookie", "stolen=1");
            answer(x, 200, new java.util.TreeMap<>(x.getRequestHeaders()).toString());
        });
        s.createContext("/official/info", x -> answer(x, name.equals("sad") ? 500 : 200, "[5,{\"name\":\"" + name + " official\",\"className\":\"org.example." + name + "\"}]"));
        s.createContext("/official/toggle", x -> answer(x, x.getRequestURI().toString().contains("name=" + name + "+official") ? 200 : 404, ""));
        s.start();
        System.out.println(name + " ready");
    }

    private static void answer(HttpExchange x, int status, String text) throws IOException {
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        x.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
        x.getResponseBody().write(body);
        x.close();
    }
}
