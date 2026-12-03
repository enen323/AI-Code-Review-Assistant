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
 * Parses a Checkstyle XML report into normalized findings. A violation without a
 * line number becomes a file-level finding ({@code lineStart = lineEnd = 0}).
 */
public class CheckstyleXmlParser {

    public List<ToolFinding> parse(Path report, SourceWorkspace workspace) {
        Document document = XmlReports.parse(report);
        NodeList files = document.getElementsByTagName("file");
        List<ToolFinding> findings = new ArrayList<>();
        for (int i = 0; i < files.getLength(); i++) {
            Element file = (Element) files.item(i);
            String filePath = RepositoryPaths.toRepositoryPath(file.getAttribute("name"), workspace);
            NodeList errors = file.getElementsByTagName("error");
            for (int j = 0; j < errors.getLength(); j++) {
                Element error = (Element) errors.item(j);
                int line = XmlReports.intAttribute(error, "line");
                findings.add(new ToolFinding(
                        SeverityMapper.TOOL_CHECKSTYLE,
                        error.getAttribute("source"),
                        SeverityMapper.forCheckstyleSeverity(error.getAttribute("severity")),
                        SeverityMapper.CATEGORY_STYLE,
                        filePath,
                        line,
                        line,
                        error.getAttribute("message")));
            }
        }
        return findings;
    }
}
