package tak.server.plugins.messaging;

import atakmap.commoncommo.protobuf.v1.MessageOuterClass.Message;
import org.dom4j.Document;
import org.dom4j.DocumentException;
import org.dom4j.Element;
import org.dom4j.io.SAXReader;
import org.jtak.pluginhost.Convert;
import org.xml.sax.SAXException;

import java.io.StringReader;
import java.util.List;
import java.util.Set;

/** Turns CoT XML into the Message type plugins send, and edits detail XML. */
public class MessageConverter {
    public MessageConverter() {
    }

    /** A Message for a CoT event string, addressed to the given groups. */
    public Message cotStringToDataMessage(String cotString, Set<String> groups, String source)
            throws DocumentException {
        parseXml(cotString);
        try {
            return Convert.toMessage(cotString, groups == null ? Set.of() : groups, source, null);
        } catch (RuntimeException e) {
            throw new DocumentException("not a valid CoT event: " + e.getMessage(), e);
        }
    }

    /** Parses XML with DTDs and external entities refused. */
    public Document parseXml(String xmlString) throws DocumentException {
        SAXReader r = new SAXReader();
        try {
            r.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            r.setFeature("http://xml.org/sax/features/external-general-entities", false);
            r.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        } catch (SAXException e) {
            throw new DocumentException("the XML parser cannot be made safe", e);
        }
        return r.read(new StringReader(xmlString));
    }

    /** A detail document whose marti element lists the given callsigns and uids. */
    public Document replaceXmlDetailDestCallsignsAndUids(
            String xmlDetail, List<String> callsigns, List<String> uids) throws DocumentException {
        Document doc = parseXml("<detail>" + (xmlDetail == null ? "" : xmlDetail) + "</detail>");
        Element detail = doc.getRootElement();
        for (Element old : detail.elements("marti")) {
            detail.remove(old);
        }
        Element marti = detail.addElement("marti");
        for (String c : callsigns) {
            marti.addElement("dest").addAttribute("callsign", c);
        }
        for (String u : uids) {
            marti.addElement("dest").addAttribute("uid", u);
        }
        return doc;
    }
}
