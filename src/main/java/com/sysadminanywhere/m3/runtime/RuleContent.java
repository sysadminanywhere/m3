package com.sysadminanywhere.m3.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.re2j.Pattern;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.xpath.XPathConstants;
import javax.xml.xpath.XPathFactory;
import org.w3c.dom.NodeList;

/** Exact scalar selectors. No dynamic expressions, scripts, or external documents. */
public final class RuleContent {
    public static final int LIMIT = 2*1024*1024;
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Pattern JSON_PATH=Pattern.compile("[$](?:[.][A-Za-z_][A-Za-z0-9_-]*|\\[[0-9]{1,8}\\])+");
    private static final Pattern XML_PATH=Pattern.compile("(/[A-Za-z_][A-Za-z0-9_.-]*)+(/@[A-Za-z_][A-Za-z0-9_.-]*)?");
    private final byte[] bytes;
    private JsonNode json;
    private org.w3c.dom.Document xml;
    private boolean jsonTried, xmlTried;

    public RuleContent(byte[] bytes) { this.bytes=bytes; }

    public static boolean required(JsonNode doc) {
        var rules=doc.path("rules");
        return !rules.findValues("jsonPath").isEmpty() || !rules.findValues("xpath").isEmpty();
    }

    public static byte[] read(JsonNode doc,Path file) throws IOException {
        if (!required(doc) || Files.size(file)>LIMIT) return null;
        try (var stream=Files.newInputStream(file)) { return stream.readNBytes(LIMIT+1); }
    }

    static boolean valid(String key,JsonNode selector) {
        String path=selector.path("path").asText("");
        return selector.size()==2 && selector.path("equals").isTextual() && path.length()<=256
                && ("jsonPath".equals(key)?JSON_PATH:XML_PATH).matcher(path).matches();
    }

    static class Unavailable extends RuntimeException {}

    boolean matches(String key,JsonNode selector) {
        if (bytes==null || bytes.length>LIMIT) throw new Unavailable();
        String path=selector.path("path").asText(), expected=selector.path("equals").asText();
        try {
            if ("jsonPath".equals(key)) {
                if (!jsonTried) { jsonTried=true; json=JSON.readTree(bytes); }
                if (json==null || json.isMissingNode()) throw new Unavailable();
                var value=json.at(path.substring(1).replace('.','/').replace('[','/').replace("]",""));
                return value.isValueNode() && !value.isNull() && expected.equals(value.asText());
            }
            if (!xmlTried) {
                xmlTried=true;
                var factory=DocumentBuilderFactory.newInstance();
                factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING,true);
                factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl",true);
                factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD,"");
                factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA,"");
                factory.setAttribute("jdk.xml.maxElementDepth",128);
                factory.setXIncludeAware(false);
                factory.setExpandEntityReferences(false);
                var parser=factory.newDocumentBuilder();
                parser.setErrorHandler(new org.xml.sax.helpers.DefaultHandler());
                xml=parser.parse(new ByteArrayInputStream(bytes));
            }
            if (xml==null) throw new Unavailable();
            var matches=(NodeList)XPathFactory.newInstance().newXPath().evaluate(path,xml,XPathConstants.NODESET);
            for (int i=0;i<matches.getLength();i++) if (expected.equals(matches.item(i).getTextContent())) return true;
            return false;
        } catch (Exception invalid) { throw new Unavailable(); }
    }
}
