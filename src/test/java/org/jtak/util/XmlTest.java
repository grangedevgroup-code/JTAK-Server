package org.jtak.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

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
}
