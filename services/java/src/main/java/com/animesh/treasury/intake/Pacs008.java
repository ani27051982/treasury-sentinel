// Author: Animesh Kumar Dubey
package com.animesh.treasury.intake;

import com.animesh.treasury.config.Problem;
import java.io.IOException;
import java.io.StringReader;
import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.OffsetDateTime;
import java.util.List;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;

/** Reads the part of an ISO 20022 credit transfer (pacs.008) that this service needs. */
final class Pacs008 {
    static final String NAMESPACE = "urn:iso:std:iso:20022:tech:xsd:pacs.008.001.08";
    private final Element transfer;

    private Pacs008(Element transfer) {
        this.transfer = transfer;
    }

    /** @throws Problem when the message is not a pacs.008 with one transfer */
    static PaymentRequest read(String xml, Rail rail) {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            // No document types and no outside files: a message may not make this service read or fetch anything.
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            var builder = factory.newDocumentBuilder();
            builder.setErrorHandler(null);
            NodeList transfers = builder.parse(new InputSource(new StringReader(xml)))
                    .getElementsByTagNameNS(NAMESPACE, "CdtTrfTxInf");
            if (transfers.getLength() != 1) {
                throw Problem.unusable("A payment message must hold exactly one transfer");
            }
            return new Pacs008((Element) transfers.item(0)).toRequest(rail);
        } catch (SAXException | IOException | ParserConfigurationException | NumberFormatException
                | DateTimeException error) {
            throw Problem.unusable("This is not a readable payment message");
        }
    }

    private PaymentRequest toRequest(Rail rail) {
        Element amount = element("IntrBkSttlmAmt");
        return new PaymentRequest(text("DbtrAcct", "Id", "Othr", "Id"), rail, new BigDecimal(amount.getTextContent().trim()),
                amount.getAttribute("Ccy"), text("CdtrAcct", "Id", "Othr", "Id"), text("Cdtr", "PstlAdr", "Ctry"),
                purpose(), OffsetDateTime.parse(text("AccptncDtTm")).toInstant());
    }

    /** The one part that may be missing: ISO 20022 does not ask for remittance information in words. */
    private String purpose() {
        Element information = child(transfer, "RmtInf");
        Element words = information == null ? null : child(information, "Ustrd");
        return words == null ? null : words.getTextContent().trim();
    }

    private String text(String... path) {
        return element(path).getTextContent().trim();
    }

    private Element element(String... path) {
        Element at = transfer;
        for (String name : List.of(path)) {
            Element next = child(at, name);
            if (next == null) {
                throw Problem.unusable("The payment message has no " + String.join("/", path));
            }
            at = next;
        }
        return at;
    }

    private static Element child(Element at, String name) {
        for (var node = at.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node instanceof Element child && name.equals(child.getLocalName())) {
                return child;
            }
        }
        return null;
    }
}
