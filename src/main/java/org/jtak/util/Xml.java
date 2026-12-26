package org.jtak.util;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Small XML element tree that refuses DTDs and external entities. */
public final class Xml {
    private static final int MAX_ENTITY_CHARS = 12;
    private static final int MAX_DEPTH = 64;
    static final int ELEMENT_BYTES = 256;
    static final int ATTRIBUTE_BYTES = 144;
    private static final int TEXT_COPIES = 2;

    public final String name;
    public final Map<String, String> attrs = new LinkedHashMap<>();
    public final List<Xml> children = new ArrayList<>();
    /** Text directly inside this element, joined. */
    public String text = "";

    public Xml(String name) {
        this.name = name;
    }

    /** Thrown when a document is not well formed. */
    public static final class XmlException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public XmlException(String msg) {
            super(msg);
        }
    }

    public String attr(String k) {
        return attrs.getOrDefault(k, "");
    }

    /** About how many bytes this element and all inside it take in memory, together with the text it is sent as. */
    public long memory() {
        long bytes = ELEMENT_BYTES + (long) TEXT_COPIES * text.length();
        for (Map.Entry<String, String> attribute : attrs.entrySet()) {
            bytes += ATTRIBUTE_BYTES + (long) TEXT_COPIES * attribute.getValue().length();
        }
        for (Xml child : children) {
            bytes += child.memory();
        }
        return bytes;
    }

    public Xml attr(String k, Object v) {
        if (v != null) {
            attrs.put(k, String.valueOf(v));
        }
        return this;
    }

    public Xml child(String n) {
        for (Xml c : children) {
            if (c.name.equals(n)) {
                return c;
            }
        }
        return null;
    }

    /** Finds a child by local name, ignoring any namespace prefix. */
    public Xml childLocal(String n) {
        for (Xml c : children) {
            if (localName(c.name).equals(n)) {
                return c;
            }
        }
        return null;
    }

    public List<Xml> all(String n) {
        List<Xml> out = new ArrayList<>();
        for (Xml c : children) {
            if (c.name.equals(n) || localName(c.name).equals(n)) {
                out.add(c);
            }
        }
        return out;
    }

    public Xml add(Xml c) {
        children.add(c);
        return c;
    }

    public Xml add(String n) {
        return add(new Xml(n));
    }

    public boolean remove(String n) {
        return children.removeIf(c -> c.name.equals(n));
    }

    public static String localName(String n) {
        int k = n.indexOf(':');
        return k < 0 ? n : n.substring(k + 1);
    }

    public static Xml parse(String doc) {
        return parse(doc, MemoryShare.bytes(MemoryShare.ONE_DOCUMENT_PERCENT));
    }

    /** Refuses a document whose elements and attributes take more memory than this. */
    static Xml parse(String doc, long mostBytes) {
        return new Parser(doc, mostBytes).document();
    }

    public static Xml parse(byte[] doc) {
        return parse(new String(doc, java.nio.charset.StandardCharsets.UTF_8));
    }

    @Override
    public String toString() {
        StringBuilder b = new StringBuilder();
        write(b);
        return b.toString();
    }

    public void write(StringBuilder b) {
        b.append('<').append(name);
        for (Map.Entry<String, String> e : attrs.entrySet()) {
            b.append(' ').append(e.getKey()).append("=\"");
            escape(b, e.getValue(), true);
            b.append('"');
        }
        if (children.isEmpty() && text.isEmpty()) {
            b.append("/>");
            return;
        }
        b.append('>');
        escape(b, text, false);
        for (Xml c : children) {
            c.write(b);
        }
        b.append("</").append(name).append('>');
    }

    /** Writes the children only, the way CoT detail XML is carried in TAK protobuf. */
    public String innerXml() {
        StringBuilder b = new StringBuilder();
        escape(b, text, false);
        for (Xml c : children) {
            c.write(b);
        }
        return b.toString();
    }

    public static String escape(String s) {
        StringBuilder b = new StringBuilder(s.length() + 8);
        escape(b, s, true);
        return b.toString();
    }

    public static void escape(StringBuilder b, String s, boolean attr) {
        for (int k = 0; k < s.length(); k++) {
            char c = s.charAt(k);
            switch (c) {
                case '<' -> b.append("&lt;");
                case '>' -> b.append("&gt;");
                case '&' -> b.append("&amp;");
                case '"' -> b.append(attr ? "&quot;" : "\"");
                case '\'' -> b.append(attr ? "&apos;" : "'");
                case '\n' -> b.append(attr ? "&#10;" : "\n");
                case '\r' -> b.append(attr ? "&#13;" : "\r");
                case '\t' -> b.append(attr ? "&#9;" : "\t");
                default -> {
                    if (isAllowed(c)) {
                        b.append(c);
                    }
                }
            }
        }
    }

    /** False for characters that no XML document may hold, which would make another program refuse all of it. */
    private static boolean isAllowed(char c) {
        return c >= ' ' && c < '\uFFFE';
    }

    private static final class Parser {
        private final String s;
        private int i;
        private long free;

        Parser(String s, long mostBytes) {
            this.s = s;
            this.free = mostBytes;
        }

        Xml document() {
            skipProlog();
            if (i >= s.length() || s.charAt(i) != '<') {
                throw new XmlException("no root element");
            }
            Xml root = element(0);
            skipMisc();
            if (i < s.length()) {
                throw new XmlException("content after the root element");
            }
            return root;
        }

        private void take(int bytes) {
            free -= bytes;
            if (free < 0) {
                throw new XmlException("it has more elements and attributes than fit into the memory of this server");
            }
        }

        private void skipWs() {
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) {
                i++;
            }
        }

        private void skipProlog() {
            if (i < s.length() && s.charAt(i) == '﻿') {
                i++;
            }
            skipMisc();
        }

        private void skipMisc() {
            while (true) {
                skipWs();
                if (s.startsWith("<?", i)) {
                    int e = s.indexOf("?>", i);
                    if (e < 0) {
                        throw new XmlException("unterminated processing instruction");
                    }
                    i = e + 2;
                } else if (s.startsWith("<!--", i)) {
                    int e = s.indexOf("-->", i);
                    if (e < 0) {
                        throw new XmlException("unterminated comment");
                    }
                    i = e + 3;
                } else if (s.startsWith("<!", i)) {
                    throw new XmlException("DTDs are not accepted");
                } else {
                    return;
                }
            }
        }

        private String nameToken() {
            int st = i;
            while (i < s.length()) {
                char c = s.charAt(i);
                if (Character.isLetterOrDigit(c) || c == '_' || c == '-' || c == '.' || c == ':') {
                    i++;
                } else {
                    break;
                }
            }
            if (st == i) {
                throw new XmlException("expected a name at offset " + st);
            }
            return s.substring(st, i);
        }

        private Xml element(int depth) {
            if (depth > MAX_DEPTH) {
                throw new XmlException("elements nested too deep");
            }
            i++;
            take(ELEMENT_BYTES);
            Xml el = new Xml(nameToken());
            while (true) {
                skipWs();
                if (i >= s.length()) {
                    throw new XmlException("unterminated start tag");
                }
                char c = s.charAt(i);
                if (c == '/') {
                    if (!s.startsWith("/>", i)) {
                        throw new XmlException("bad empty tag");
                    }
                    i += 2;
                    return el;
                }
                if (c == '>') {
                    i++;
                    break;
                }
                take(ATTRIBUTE_BYTES);
                String an = nameToken();
                skipWs();
                if (i >= s.length() || s.charAt(i) != '=') {
                    throw new XmlException("expected '=' after attribute " + an);
                }
                i++;
                skipWs();
                if (i >= s.length()) {
                    throw new XmlException("unterminated attribute");
                }
                char q = s.charAt(i);
                if (q != '"' && q != '\'') {
                    throw new XmlException("attribute value must be quoted");
                }
                int e = s.indexOf(q, i + 1);
                if (e < 0) {
                    throw new XmlException("unterminated attribute value");
                }
                el.attrs.put(an, unescape(s.substring(i + 1, e)));
                i = e + 1;
            }
            StringBuilder text = new StringBuilder();
            while (true) {
                if (i >= s.length()) {
                    throw new XmlException("missing end tag for " + el.name);
                }
                int lt = s.indexOf('<', i);
                if (lt < 0) {
                    throw new XmlException("missing end tag for " + el.name);
                }
                if (lt > i) {
                    text.append(unescape(s.substring(i, lt)));
                    i = lt;
                }
                if (s.startsWith("</", i)) {
                    i += 2;
                    String en = nameToken();
                    if (!en.equals(el.name)) {
                        throw new XmlException("end tag " + en + " does not match " + el.name);
                    }
                    skipWs();
                    if (i >= s.length() || s.charAt(i) != '>') {
                        throw new XmlException("bad end tag");
                    }
                    i++;
                    String t = text.toString();
                    el.text = el.children.isEmpty() ? t : t.strip();
                    return el;
                } else if (s.startsWith("<!--", i)) {
                    int e = s.indexOf("-->", i);
                    if (e < 0) {
                        throw new XmlException("unterminated comment");
                    }
                    i = e + 3;
                } else if (s.startsWith("<![CDATA[", i)) {
                    int e = s.indexOf("]]>", i);
                    if (e < 0) {
                        throw new XmlException("unterminated CDATA");
                    }
                    text.append(s, i + 9, e);
                    i = e + 3;
                } else if (s.startsWith("<?", i)) {
                    int e = s.indexOf("?>", i);
                    if (e < 0) {
                        throw new XmlException("unterminated processing instruction");
                    }
                    i = e + 2;
                } else if (s.startsWith("<!", i)) {
                    throw new XmlException("declarations are not accepted inside elements");
                } else {
                    el.children.add(element(depth + 1));
                }
            }
        }
    }

    static String unescape(String t) {
        int amp = t.indexOf('&');
        if (amp < 0) {
            return t;
        }
        StringBuilder b = new StringBuilder(t.length());
        int k = 0;
        while (k < t.length()) {
            char c = t.charAt(k);
            if (c != '&') {
                b.append(c);
                k++;
                continue;
            }
            int semi = t.indexOf(';', k);
            if (semi < 0 || semi - k > MAX_ENTITY_CHARS) {
                throw new XmlException("bad entity reference");
            }
            String ent = t.substring(k + 1, semi);
            switch (ent) {
                case "lt" -> b.append('<');
                case "gt" -> b.append('>');
                case "amp" -> b.append('&');
                case "quot" -> b.append('"');
                case "apos" -> b.append('\'');
                default -> {
                    if (ent.startsWith("#")) {
                        int cp;
                        try {
                            cp = ent.startsWith("#x") || ent.startsWith("#X")
                                    ? Integer.parseInt(ent.substring(2), 16)
                                    : Integer.parseInt(ent.substring(1));
                        } catch (NumberFormatException e) {
                            throw new XmlException("bad character reference");
                        }
                        boolean surrogate = cp >= Character.MIN_SURROGATE && cp <= Character.MAX_SURROGATE;
                        if (!Character.isValidCodePoint(cp) || surrogate) {
                            throw new XmlException("bad character reference");
                        }
                        b.appendCodePoint(cp);
                    } else {
                        throw new XmlException("unknown entity &" + ent + ";");
                    }
                }
            }
            k = semi + 1;
        }
        return b.toString();
    }
}
