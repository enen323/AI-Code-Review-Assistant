package com.ai.code.review.tool;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.ErrorHandler;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Reads tool XML reports with external entity resolution disabled. A missing or
 * malformed report raises {@link ToolOutputException} so it becomes a tool
 * failure instead of an empty successful result.
 */
final class XmlReports {

    private XmlReports() {
    }

    static Document parse(Path report) {
        if (report == null || !Files.isRegularFile(report)) {
            throw new ToolOutputException("XML report not found: " + report);
        }
        try (InputStream in = Files.newInputStream(report)) {
            return documentBuilder().parse(in);
        } catch (IOException | SAXException e) {
            throw new ToolOutputException("Invalid XML report " + report.getFileName() + ": " + e.getMessage(), e);
        }
    }

    /** Returns the integer attribute, or 0 when absent or unparseable (file-level finding). */
    static int intAttribute(Element element, String name) {
        if (element == null) {
            return 0;
        }
        String value = element.getAttribute(name);
        if (value.isBlank()) {
            return 0;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** Returns the trimmed text of the first child element with the given tag, or "". */
    static String text(Element parent, String tagName) {
        NodeList nodes = parent.getElementsByTagName(tagName);
        return nodes.getLength() == 0 ? "" : nodes.item(0).getTextContent().trim();
    }

    private static DocumentBuilder documentBuilder() {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            DocumentBuilder builder = factory.newDocumentBuilder();
            // Fail instead of printing parser noise to the application log.
            builder.setErrorHandler(new ErrorHandler() {
                @Override
                public void warning(SAXParseException exception) {
                }

                @Override
                public void error(SAXParseException exception) throws SAXException {
                    throw exception;
                }

                @Override
                public void fatalError(SAXParseException exception) throws SAXException {
                    throw exception;
                }
            });
            return builder;
        } catch (ParserConfigurationException e) {
            throw new IllegalStateException("Failed to configure secure XML parser: " + e.getMessage(), e);
        }
    }
}
