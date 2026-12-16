package com.sysadminanywhere.m3.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class MessagePipelineTest {
    @TempDir Path temp;
    final ObjectMapper mapper=new ObjectMapper();
    byte[] apply(byte[] data,String... types) throws IOException {
        var steps=mapper.createArrayNode();
        for (String type:types) steps.addObject().put("type",type).put("resource","test."+type);
        return new MessagePipeline(temp.toString()).apply(data,steps);
    }

    @Test void roundTripFormats() throws Exception {
        byte[] csv="code,value\r\nA,123\r\n".getBytes();
        byte[] original=csv.clone();
        var json=apply(csv,"csvToJson","zip","gzip","gunzip","unzip");
        assertArrayEquals(original,csv);
        assertEquals("123",mapper.readTree(json).get(0).path("value").asText());
        assertArrayEquals(original,apply(json,"jsonToCsv"));
        var tree=mapper.createObjectNode().put("a","field").put("b","other");
        assertEquals(tree,mapper.readTree(apply(mapper.writeValueAsBytes(tree),"jsonToXml","xmlToJson")));
        var steps=mapper.createArrayNode();
        steps.addObject().put("type","transcode").put("from","UTF-8").put("to","windows-1251");
        assertEquals("тест",new String(new MessagePipeline("").apply("тест".getBytes(java.nio.charset.StandardCharsets.UTF_8),steps),"windows-1251"));
    }

    @Test void validatesSchemasAndTransformsXml() throws Exception {
        Files.writeString(temp.resolve("test.jsonSchema"),"""
            {"type":"object","required":["id"]}
            """);
        var data=mapper.writeValueAsBytes(java.util.Map.of("id",1));
        assertArrayEquals(data,apply(data,"jsonSchema"));
        assertThrows(IOException.class,()->apply("{}".getBytes(),"jsonSchema"));
        Files.writeString(temp.resolve("test.xsd"),"""
            <xs:schema xmlns:xs="http://www.w3.org/2001/XMLSchema"><xs:element name="item" type="xs:string"/></xs:schema>
            """);
        Files.writeString(temp.resolve("test.xslt"),"""
            <xsl:stylesheet version="1.0" xmlns:xsl="http://www.w3.org/1999/XSL/Transform">
            <xsl:output method="text"/><xsl:template match="/"><xsl:value-of select="/item"/></xsl:template>
            </xsl:stylesheet>
            """);
        assertEquals("123",new String(apply("<item>123</item>".getBytes(),"xsd","xslt")));
        assertThrows(IOException.class,()->apply("<other/>".getBytes(),"xsd"));
        assertThrows(IOException.class,()->apply("<!DOCTYPE a SYSTEM 'file:///missing'><a/>".getBytes(),"xmlToJson"));
    }

    @Test void boundsExpansionAndRejectsBadResources() throws Exception {
        var output=new java.io.ByteArrayOutputStream();
        try (var gzip=new java.util.zip.GZIPOutputStream(output)) { gzip.write(new byte[MessagePipeline.LIMIT+1]); }
        assertThrows(IOException.class,()->apply(output.toByteArray(),"gunzip"));
        var steps=mapper.createArrayNode();
        steps.addObject().put("type","xslt").put("resource","../file");
        var errors=new java.util.ArrayList<String>();
        MessagePipeline.validate(steps,"path",errors);
        assertFalse(errors.isEmpty());
    }
}
