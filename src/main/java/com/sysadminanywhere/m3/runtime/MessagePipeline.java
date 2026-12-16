package com.sysadminanywhere.m3.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.xml.XmlMapper;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SpecVersion;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVPrinter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.zip.*;
import javax.xml.XMLConstants;
import javax.xml.stream.XMLInputFactory;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.stream.StreamResult;
import javax.xml.transform.stream.StreamSource;
import javax.xml.validation.SchemaFactory;

@Component
public final class MessagePipeline {
    public static final int LIMIT=2*1024*1024;
    private static final Set<String> TYPES=Set.of("gzip","gunzip","zip","unzip","transcode","jsonToCsv","csvToJson",
            "jsonToXml","xmlToJson","xslt","xsd","jsonSchema");
    private static final ObjectMapper JSON=new ObjectMapper()
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final String resources;

    public MessagePipeline(@Value("${m3.pipeline.directory:}") String resources) { this.resources=resources; }

    public static void validate(JsonNode steps,String path,List<String> errors) {
        if (!steps.isArray() || steps.size()>12) { errors.add(path+": expected up to 12 stages"); return; }
        for (int i=0;i<steps.size();i++) {
            var step=steps.get(i);
            String type=step.path("type").asText();
            boolean valid=TYPES.contains(type);
            if (Set.of("xslt","xsd","jsonSchema").contains(type))
                valid=step.path("resource").asText().matches("[A-Za-z0-9_-][A-Za-z0-9_.-]{0,127}");
            if ("transcode".equals(type)) {
                try { charset(step,"from"); charset(step,"to"); }
                catch (IllegalArgumentException ex) { valid=false; }
            }
            if (!valid) errors.add(path+"["+i+"]: invalid stage");
        }
    }

    private static Charset charset(JsonNode step,String name) {
        return Charset.forName(step.path(name).asText());
    }

    public byte[] apply(byte[] input,JsonNode steps) throws IOException {
        if (input.length>LIMIT) throw new IOException("Pipeline input too large");
        byte[] bytes=input;
        for (var step:steps) {
            String type=step.path("type").asText();
            var out=new BoundedOutput();
            try {
                var in=new ByteArrayInputStream(bytes);
                switch(type) {
                    case "gzip" -> { try (var gzip=new GZIPOutputStream(out)) { gzip.write(bytes); } }
                    case "gunzip" -> { try (var gzip=new GZIPInputStream(in)) { gzip.transferTo(out); } }
                    case "zip" -> {
                        try (var zip=new ZipOutputStream(out)) {
                            var entry=new ZipEntry("payload");
                            entry.setTimeLocal(java.time.LocalDateTime.of(2000,1,1,0,0));
                            zip.putNextEntry(entry);
                            zip.write(bytes);
                            zip.closeEntry();
                        }
                    }
                    case "unzip" -> {
                        try (var zip=new ZipInputStream(in)) {
                            var entry=zip.getNextEntry();
                            if (entry==null || entry.isDirectory()) throw new IOException();
                            zip.transferTo(out);
                            if (zip.getNextEntry()!=null) throw new IOException();
                        }
                    }
                    case "transcode" -> {
                        var text=charset(step,"from").newDecoder().decode(ByteBuffer.wrap(bytes));
                        var encoded=charset(step,"to").newEncoder().encode(text);
                        out.write(encoded.array(),encoded.arrayOffset()+encoded.position(),encoded.remaining());
                    }
                    case "csvToJson" -> csvToJson(bytes,out);
                    case "jsonToCsv" -> jsonToCsv(bytes,out);
                    case "jsonToXml" -> {
                        JsonNode tree=JSON.readTree(bytes);
                        checkNames(tree);
                        new XmlMapper().writer().withRootName("document").writeValue(out,tree);
                    }
                    case "xmlToJson" -> {
                        var factory=XMLInputFactory.newDefaultFactory();
                        factory.setProperty(XMLInputFactory.SUPPORT_DTD,false);
                        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES,false);
                        factory.setProperty("jdk.xml.maxElementDepth",128);
                        var reader=factory.createXMLStreamReader(in);
                        try {
                            while (!reader.isStartElement()) {
                                if (reader.next()==javax.xml.stream.XMLStreamConstants.DTD) throw new IOException();
                            }
                            var xml=new XmlMapper(factory);
                            try (var parser=xml.getFactory().createParser(reader)) {
                                JSON.writeValue(out,xml.readTree(parser));
                            }
                        } finally { reader.close(); }
                    }
                    case "xslt" -> {
                        var factory=TransformerFactory.newDefaultInstance();
                        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING,true);
                        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD,"");
                        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_STYLESHEET,"");
                        var transform=factory.newTransformer(new StreamSource(new ByteArrayInputStream(resource(step))));
                        transform.transform(new StreamSource(in),new StreamResult(out));
                    }
                    case "xsd" -> {
                        var factory=SchemaFactory.newDefaultInstance();
                        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING,true);
                        factory.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD,"");
                        factory.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA,"");
                        var validator=factory.newSchema(new StreamSource(new ByteArrayInputStream(resource(step)))).newValidator();
                        validator.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD,"");
                        validator.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA,"");
                        validator.validate(new StreamSource(in));
                        continue;
                    }
                    case "jsonSchema" -> {
                        var schema=JSON.readTree(resource(step));
                        if (!schema.findValues("$ref").isEmpty() || !schema.findValues("$dynamicRef").isEmpty())
                            throw new IOException();
                        var validator=JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(schema);
                        if (!validator.validate(JSON.readTree(bytes)).isEmpty()) throw new IOException();
                        continue;
                    }
                    default -> throw new IOException();
                }
                bytes=out.toByteArray();
            } catch (Exception failure) {
                throw new IOException("Pipeline stage failed: "+type);
            }
        }
        return bytes;
    }

    private byte[] resource(JsonNode step) throws IOException {
        String name=step.path("resource").asText();
        if (resources.isBlank() || !name.matches("[A-Za-z0-9_-][A-Za-z0-9_.-]{0,127}")) throw new IOException();
        Path root=Path.of(resources).toRealPath();
        Path file=root.resolve(name).toRealPath();
        if (!file.getParent().equals(root) || !Files.isRegularFile(file) || Files.size(file)>LIMIT) throw new IOException();
        return Files.readAllBytes(file);
    }

    private static void checkNames(JsonNode node) throws IOException {
        var names=node.fieldNames();
        while (names.hasNext()) if (!names.next().matches("[A-Za-z_][A-Za-z0-9_.-]*")) throw new IOException();
        for (var child:node) checkNames(child);
    }

    private static void csvToJson(byte[] bytes,OutputStream out) throws IOException {
        var format=CSVFormat.RFC4180.builder().setHeader().setSkipHeaderRecord(true).get();
        var reader=new InputStreamReader(new ByteArrayInputStream(bytes),StandardCharsets.UTF_8.newDecoder());
        try (var csv=format.parse(reader);var writer=JSON.getFactory().createGenerator(out)) {
            var headers=csv.getHeaderNames();
            if (headers.isEmpty() || headers.size()!=new HashSet<>(headers).size()) throw new IOException();
            writer.writeStartArray();
            for (var record:csv) {
                if (!record.isConsistent()) throw new IOException();
                writer.writeObject(record.toMap());
            }
            writer.writeEndArray();
        }
    }

    private static void jsonToCsv(byte[] bytes,OutputStream out) throws IOException {
        var rows=JSON.readTree(bytes);
        if (!rows.isArray() || rows.isEmpty() || !rows.get(0).isObject() || rows.get(0).isEmpty()) throw new IOException();
        var names=new LinkedHashSet<String>();
        rows.get(0).fieldNames().forEachRemaining(names::add);
        try (var csv=new CSVPrinter(new OutputStreamWriter(out,StandardCharsets.UTF_8),CSVFormat.RFC4180)) {
            csv.printRecord(names);
            for (var row:rows) {
                if (!row.isObject() || row.size()!=names.size()) throw new IOException();
                for (String name:names) {
                    if (!row.has(name) || !row.path(name).isValueNode()) throw new IOException();
                    csv.print(row.path(name).asText(""));
                }
                csv.println();
            }
        }
    }

    private static final class BoundedOutput extends ByteArrayOutputStream {
        @Override public void write(int b) {
            if (count>=LIMIT) throw new IllegalStateException();
            super.write(b);
        }
        @Override public void write(byte[] b,int off,int len) {
            if (len>LIMIT-count) throw new IllegalStateException();
            super.write(b,off,len);
        }
    }
}
