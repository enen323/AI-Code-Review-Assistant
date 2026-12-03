package com.ai.code.review.tool;

import com.ai.code.review.contract.SourceWorkspace;
import com.ai.code.review.contract.ToolFinding;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Parses a SpotBugs XML report into normalized findings. Missing line numbers
 * become a file-level finding ({@code lineStart = lineEnd = 0}).
 */
public class SpotBugsXmlParser {

    public List<ToolFinding> parse(Path report, SourceWorkspace workspace) {
        Document document = XmlReports.parse(report);
        NodeList bugs = document.getElementsByTagName("BugInstance");
        List<ToolFinding> findings = new ArrayList<>(bugs.getLength());
        for (int i = 0; i < bugs.getLength(); i++) {
            findings.add(toFinding((Element) bugs.item(i), workspace));
        }
        return findings;
    }

    private ToolFinding toFinding(Element bug, SourceWorkspace workspace) {
        Element sourceLine = primarySourceLine(bug);
        String sourcePath = sourceLine == null ? "" : sourceLine.getAttribute("sourcepath");
        if (sourcePath.isBlank()) {
            sourcePath = derivedSourcePath(bug, sourceLine);
        }
        int lineStart = XmlReports.intAttribute(sourceLine, "start");
        int lineEnd = Math.max(lineStart, XmlReports.intAttribute(sourceLine, "end"));
        return new ToolFinding(
                SeverityMapper.TOOL_SPOTBUGS,
                bug.getAttribute("type"),
                SeverityMapper.forSpotBugsPriority(bug.getAttribute("priority")),
                SeverityMapper.CATEGORY_SECURITY,
                RepositoryPaths.toRepositoryPath(sourcePath, workspace),
                lineStart,
                lineEnd,
                message(bug));
    }

    private Element primarySourceLine(Element bug) {
        NodeList lines = bug.getElementsByTagName("SourceLine");
        Element firstWithStart = null;
        for (int i = 0; i < lines.getLength(); i++) {
            Element line = (Element) lines.item(i);
            if ("true".equals(line.getAttribute("primary"))) {
                return line;
            }
            if (firstWithStart == null && !line.getAttribute("start").isBlank()) {
                firstWithStart = line;
            }
        }
        if (firstWithStart != null) {
            return firstWithStart;
        }
        return lines.getLength() == 0 ? null : (Element) lines.item(0);
    }

    /** SpotBugs omits {@code sourcepath} for some bug types; rebuild it from the class package. */
    private String derivedSourcePath(Element bug, Element sourceLine) {
        String sourceFile = sourceLine == null ? "" : sourceLine.getAttribute("sourcefile");
        if (sourceFile.isBlank()) {
            return "";
        }
        NodeList classes = bug.getElementsByTagName("Class");
        String className = classes.getLength() == 0 ? "" : ((Element) classes.item(0)).getAttribute("classname");
        int lastDot = className.lastIndexOf('.');
        return lastDot < 0 ? sourceFile : className.substring(0, lastDot).replace('.', '/') + "/" + sourceFile;
    }

    private String message(Element bug) {
        String longMessage = XmlReports.text(bug, "LongMessage");
        if (!longMessage.isBlank()) {
            return longMessage;
        }
        String shortMessage = XmlReports.text(bug, "ShortMessage");
        return shortMessage.isBlank() ? bug.getAttribute("type") : shortMessage;
    }
}
