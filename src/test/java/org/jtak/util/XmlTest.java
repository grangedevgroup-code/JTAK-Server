package org.jtak.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;

import org.junit.jupiter.api.Test;

/** Reading and writing small XML documents, and refusing broken ones. */
class XmlTest {
    @Test
    void brokenDocumentsAreRefusedWithAReason() {
        for (Map.Entry<String, String> e : Map.ofEntries(Map.entry("", "no root element"), Map.entry("text", "no root element"), Map.entry("<a/><b/>", "content after the root element"),
                Map.entry("<?xml", "unterminated processing instruction"), Map.entry("<!-- a", "unterminated comment"), Map.entry("<!DOCTYPE a><a/>", "DTDs are not accepted"),
                Map.entry("<>", "expected a name at offset 1"), Map.entry("<a", "unterminated start tag"), Map.entry("<a/b>", "bad empty tag"), Map.entry("<a b>", "expected '=' after attribute b"),
                Map.entry("<a b=", "unterminated attribute"), Map.entry("<a b=c>", "attribute value must be quoted"), Map.entry("<a b='c>", "unterminated attribute value"),
                Map.entry("<a>", "missing end tag for a"), Map.entry("<a>text", "missing end tag for a"), Map.entry("<a></b>", "end tag b does not match a"), Map.entry("<a></a ", "bad end tag"),
                Map.entry("<a><!-- b", "unterminated comment"), Map.entry("<a><![CDATA[b", "unterminated CDATA"), Map.entry("<a><?b", "unterminated processing instruction"),
                Map.entry("<a><!ELEMENT b></a>", "declarations are not accepted inside elements"), Map.entry("<a>&lt</a>", "bad entity reference"), Map.entry("<a>&evil;</a>", "unknown entity &evil;"),
                Map.entry("<a>&#zz;</a>", "bad character reference"), Map.entry("<a>&#xD800;</a>", "bad character reference"), Map.entry("<a>&#1114112;</a>", "bad character reference")).entrySet()) {
            assertEquals(e.getValue(), assertThrows(Xml.XmlException.class, () -> Xml.parse(e.getKey()), e.getKey()).getMessage(), e.getKey());
        }
        assertEquals("elements nested too deep", assertThrows(Xml.XmlException.class, () -> Xml.parse("<a>".repeat(1000))).getMessage());
    }

    @Test
    void everyPartOfADocumentIsRead() {
        Xml x = Xml.parse("\uFEFF<?xml version='1.0'?><!-- one --><t:a b='&lt;&#65;&#x42;&apos;&quot;&gt;' c = \"2\"><!-- two --><?skip me?><![CDATA[1 < 2]]> &amp; more<n:d>x</n:d></t:a><!-- end -->");
        assertEquals("<AB'\">", x.attr("b"));
        assertEquals("2", x.attr("c"));
        assertEquals("1 < 2 & more", x.text);
        assertEquals("x", x.childLocal("d").text);
        assertNull(x.childLocal("none"));
        assertNull(x.child("d"));
    }

    @Test
    void writtenTextReadsBackTheSame() {
        String odd = "<&>\"'\n\r\t end";
        Xml x = new Xml("a").attr("b", odd).attr("none", null);
        x.text = odd;
        Xml back = Xml.parse(x.toString());
        assertEquals(odd, back.attr("b"));
        assertEquals(odd, back.text);
        x.text = "in\u0001side";
        x.add("c").attr("d", 5);
        assertEquals("inside<c d=\"5\"/>", x.innerXml());
    }

    /** One forbidden character from one device would otherwise make every other device drop the whole message. */
    @Test
    void nothingAnotherProgramRefusesIsWritten() throws Exception {
        javax.xml.parsers.DocumentBuilder other = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder();
        StringBuilder all = new StringBuilder();
        for (int c = 0; c <= Character.MAX_VALUE; c++) {
            if (!Character.isSurrogate((char) c)) {
                all.append((char) c);
            }
        }
        Xml x = new Xml("a").attr("b", all);
        x.text = all.append("\uD83D\uDE80").toString();
        byte[] written = x.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String read = other.parse(new java.io.ByteArrayInputStream(written)).getDocumentElement().getTextContent();
        assertTrue(read.endsWith("\uFFFD\uD83D\uDE80"), "allowed characters were lost");
        assertEquals("", Xml.parse("<a b='&#xFFFE;&#XFFFF;&#1;'/>").toString().replaceAll("<a b=\"(.*)\"/>", "$1"));
        for (String bad : new String[] {"<a>&#x110000;</a>", "<a>&#xD800;</a>", "<a>&averylongentitynamethatnobodyuses;</a>", "<a>&amp</a>"}) {
            assertThrows(Xml.XmlException.class, () -> Xml.parse(bad), bad);
        }
    }

    @Test
    void elementsAreFoundWithAndWithoutTheirPrefix() {
        Xml x = Xml.parse("<a xmlns:k='urn:k'><k:b/><b/><c/></a>");
        assertEquals(2, x.all("b").size());
        assertEquals(1, x.all("k:b").size());
        assertEquals(0, x.all("d").size());
    }

    @Test
    void valuesKeepTheirLineBreaksAndQuotes() {
        String odd = "a'b\"c\nd\re\tf<g>&h";
        Xml element = new Xml("e").attr("value", odd);
        element.text = odd;
        String written = element.toString();
        assertTrue(written.contains("value=\"a&apos;b&quot;c&#10;d&#13;e&#9;f&lt;g&gt;&amp;h\""), written);
        assertTrue(written.contains(">a'b\"c\nd"), written);
        assertEquals(odd, Xml.parse(written).attr("value"));
        assertEquals("a&apos;b&quot;c&#10;", Xml.escape("a'b\"c\n"));
    }

    @Test
    void childrenAreFoundAndRemovedByName() {
        Xml parent = Xml.parse("<p> <a n='1'/> text <b/> <a n='2'/> </p>".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals("1", parent.child("a").attr("n"));
        assertEquals("text", parent.text);
        assertTrue(parent.innerXml().startsWith("text<a n=\"1\""), parent.innerXml());
        assertTrue(parent.remove("a"));
        assertTrue(!parent.remove("a"));
        assertNull(parent.child("a"));
        assertEquals("b", parent.child("b").name);
        assertEquals("  only text ", Xml.parse("<p>  only text </p >").text);
    }

    @Test
    void nestingEndsAtTheXmlLimit() {
        int deepest = 0;
        while (deepest < 1000 && isRead("<a>".repeat(deepest + 1) + "</a>".repeat(deepest + 1))) {
            deepest++;
        }
        assertEquals(65, deepest);
    }

    private static boolean isRead(String text) {
        try {
            return Xml.parse(text) != null;
        } catch (Xml.XmlException e) {
            return false;
        }
    }
}
