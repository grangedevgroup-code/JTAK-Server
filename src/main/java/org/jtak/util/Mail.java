package org.jtak.util;

import org.jtak.Config;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/** Sends plain text email through the SMTP server in the configuration. */
public final class Mail {
    private static final Logger LOG = Logger.getLogger(Mail.class.getName());
    private static final Pattern ADDRESS = Pattern.compile("[^\\s<>()\\[\\],;:\"@]{1,64}@[A-Za-z0-9.\\-]{1,253}");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static volatile SSLSocketFactory tlsFactory = (SSLSocketFactory) SSLSocketFactory.getDefault();

    private Mail() {
    }

    /** Thrown when email is not set up or the mail server refuses the message. */
    public static final class MailException extends IOException {
        public MailException(String message) {
            super(message);
        }
    }

    /** True for a plain address such as name@example.com. */
    public static boolean validAddress(String a) {
        return a != null && ADDRESS.matcher(a).matches() && !a.contains("..");
    }

    /** Replaces the TLS socket factory, for tests against a server with its own certificate. */
    public static void useTlsFactory(SSLSocketFactory f) {
        tlsFactory = f;
    }

    /** Sends in the background and logs a failure. */
    public static void sendLater(Config c, String to, String subject, String body) {
        Thread.ofVirtual().name("mail").start(() -> {
            try {
                send(c, to, subject, body);
            } catch (IOException e) {
                LOG.log(Level.WARNING, "email to " + to + " failed: " + e.getMessage());
            }
        });
    }

    public static void send(Config c, String to, String subject, String body) throws IOException {
        if (!c.emailReady()) {
            throw new MailException("email is not set up on this server");
        }
        if (!validAddress(to)) {
            throw new MailException("bad email address: " + to);
        }
        String from = bare(c.emailFrom);
        if (!validAddress(from)) {
            throw new MailException("bad sender address: " + c.emailFrom);
        }
        boolean implicitTls = c.emailSecurity.equals("tls");
        int port = c.emailPort > 0 ? c.emailPort : implicitTls ? 465 : 587;
        Socket raw = new Socket();
        raw.connect(new InetSocketAddress(c.emailHost, port), 15_000);
        raw.setSoTimeout(60_000);
        Session s = new Session(implicitTls ? wrap(raw, c.emailHost, port) : raw);
        try {
            s.expect(220);
            List<String> ext = s.ehlo();
            if (!implicitTls && !c.emailSecurity.equals("none")) {
                if (!has(ext, "STARTTLS")) {
                    throw new MailException("the mail server does not offer STARTTLS; set security to tls or none");
                }
                s.command("STARTTLS", 220);
                s = new Session(wrap(s.socket, c.emailHost, port));
                ext = s.ehlo();
            }
            if (!c.emailUsername.isEmpty()) {
                boolean encrypted = s.socket instanceof SSLSocket;
                if (!encrypted && !InetAddress.getByName(c.emailHost).isLoopbackAddress()) {
                    throw new MailException("refusing to send the mail password over an unencrypted connection");
                }
                String auth = authLine(ext);
                if (auth.contains("PLAIN")) {
                    s.command("AUTH PLAIN " + b64("\0" + c.emailUsername + "\0" + c.emailPassword), 235);
                } else if (auth.contains("LOGIN")) {
                    s.command("AUTH LOGIN", 334);
                    s.command(b64(c.emailUsername), 334);
                    s.command(b64(c.emailPassword), 235);
                } else {
                    throw new MailException("the mail server offers no password sign-in this client supports");
                }
            }
            s.command("MAIL FROM:<" + from + ">", 250);
            s.command("RCPT TO:<" + to + ">", 250);
            s.command("DATA", 354);
            s.write(message(c, from, to, subject, body));
            s.command(".", 250);
            s.command("QUIT", 221);
        } finally {
            s.socket.close();
        }
    }

    private static String message(Config c, String from, String to, String subject, String body) {
        byte[] id = new byte[12];
        RANDOM.nextBytes(id);
        String host = c.emailHost.replaceAll("[^A-Za-z0-9.\\-]", "");
        StringBuilder m = new StringBuilder();
        m.append("From: ").append(header(c.name)).append(" <").append(from).append(">\r\n");
        m.append("To: <").append(to).append(">\r\n");
        m.append("Subject: ").append(header(subject)).append("\r\n");
        m.append("Date: ").append(DateTimeFormatter.RFC_1123_DATE_TIME.format(ZonedDateTime.now())).append("\r\n");
        m.append("Message-ID: <").append(HexFormat.of().formatHex(id)).append('@').append(host).append(">\r\n");
        m.append("MIME-Version: 1.0\r\nContent-Type: text/plain; charset=utf-8\r\n");
        m.append("Content-Transfer-Encoding: base64\r\n\r\n");
        String text = body.replace("\r\n", "\n").replace("\n", "\r\n");
        String enc = Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
        for (int i = 0; i < enc.length(); i += 76) {
            m.append(enc, i, Math.min(enc.length(), i + 76)).append("\r\n");
        }
        return m.toString();
    }

    /** A header value with line breaks removed, encoded when it is not plain ASCII. */
    static String header(String v) {
        String clean = v.replaceAll("[\\r\\n]+", " ");
        if (clean.chars().allMatch(ch -> ch >= 0x20 && ch < 0x7f)) {
            return clean;
        }
        return "=?utf-8?B?" + b64(clean) + "?=";
    }

    private static String bare(String from) {
        int lt = from.lastIndexOf('<');
        int gt = from.lastIndexOf('>');
        return lt >= 0 && gt > lt ? from.substring(lt + 1, gt).strip() : from.strip();
    }

    private static boolean has(List<String> ext, String name) {
        for (String e : ext) {
            if (e.toUpperCase(Locale.ROOT).split(" ")[0].equals(name)) {
                return true;
            }
        }
        return false;
    }

    private static String authLine(List<String> ext) {
        for (String e : ext) {
            String u = e.toUpperCase(Locale.ROOT);
            if (u.startsWith("AUTH ") || u.startsWith("AUTH=")) {
                return u;
            }
        }
        return "";
    }

    private static String b64(String s) {
        return Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }

    private static SSLSocket wrap(Socket raw, String host, int port) throws IOException {
        SSLSocket t = (SSLSocket) tlsFactory.createSocket(raw, host, port, true);
        SSLParameters p = t.getSSLParameters();
        p.setEndpointIdentificationAlgorithm("HTTPS");
        p.setProtocols(new String[] {"TLSv1.3", "TLSv1.2"});
        t.setSSLParameters(p);
        t.startHandshake();
        return t;
    }

    /** One SMTP conversation over a socket. */
    private static final class Session {
        final Socket socket;
        final BufferedReader in;
        final OutputStream out;

        Session(Socket socket) throws IOException {
            this.socket = socket;
            this.in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            this.out = socket.getOutputStream();
        }

        List<String> reply(int want) throws IOException {
            List<String> lines = new ArrayList<>();
            while (true) {
                String line = in.readLine();
                if (line == null) {
                    throw new MailException("the mail server closed the connection");
                }
                if (line.length() < 3 || !line.substring(0, 3).chars().allMatch(ch -> ch >= '0' && ch <= '9')) {
                    throw new MailException("the mail server sent an unreadable reply");
                }
                lines.add(line.length() > 4 ? line.substring(4) : "");
                if (line.length() == 3 || line.charAt(3) == ' ') {
                    int code = Integer.parseInt(line.substring(0, 3));
                    if (code != want && !(want == 250 && code == 251)) {
                        throw new MailException("the mail server answered " + line);
                    }
                    return lines;
                }
            }
        }

        void expect(int want) throws IOException {
            reply(want);
        }

        List<String> command(String line, int want) throws IOException {
            write(line + "\r\n");
            return reply(want);
        }

        List<String> ehlo() throws IOException {
            String me = "localhost";
            try {
                me = InetAddress.getLocalHost().getHostName().replaceAll("[^A-Za-z0-9.\\-]", "");
            } catch (IOException e) {
                LOG.log(Level.FINE, "local host name unknown", e);
            }
            List<String> lines = command("EHLO " + (me.isEmpty() ? "localhost" : me), 250);
            return lines.subList(Math.min(1, lines.size()), lines.size());
        }

        void write(String s) throws IOException {
            if (s.startsWith(".") && !s.equals(".\r\n")) {
                s = "." + s;
            }
            out.write(s.replace("\r\n.", "\r\n..").getBytes(StandardCharsets.UTF_8));
            out.flush();
        }
    }
}
