package com.sysadminanywhere.m3.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.google.re2j.Pattern;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

public final class RuleEvaluator {
    private RuleEvaluator() {}

    public record Decision(String ruleId, String recipientId, String group, boolean selected, String reason) {}

    public static List<Decision> evaluate(JsonNode document,String source,String name,long size) {
        return evaluate(document,source,name,size,null);
    }

    public static List<Decision> evaluate(JsonNode document,String source,String name,long size,byte[] bytes) {
        var content=new RuleContent(bytes);
        boolean first = false;
        for (var item : document.path("sources")) if (source.equals(item.path("id").asText()))
            first = "FIRST_MATCHING".equals(item.path("ruleSelection").asText());
        var rules = new ArrayList<JsonNode>();
        document.path("rules").forEach(rules::add);
        rules.sort(Comparator.comparingInt((JsonNode rule) -> rule.path("priority").asInt()).reversed());
        var result = new ArrayList<Decision>();
        boolean matched = false;
        for (var rule : rules) {
            boolean referenced = false;
            for (var id : rule.path("sourceIds")) if (source.equals(id.asText())) referenced = true;
            String group = rule.path("executionGroup").asText("default");
            String reason;
            if (!referenced) reason = "OTHER_SOURCE";
            else if (!rule.path("enabled").asBoolean(true)) reason = "DISABLED";
            else if (matched && first) reason = "FIRST_MATCHING";
            else {
                try { reason=mismatch(rule.path("condition"),name,size,content); }
                catch (RuleContent.Unavailable invalid) { reason="CONTENT_UNAVAILABLE"; }
            }
            if (reason == null) matched = true;
            result.add(new Decision(rule.path("id").asText(),rule.path("recipientId").asText(),
                    group.isBlank()?"default":group,reason==null,reason==null?"MATCH":reason));
        }
        return result;
    }

    private static String mismatch(JsonNode condition,String name,long size,RuleContent content) {
        var fields = condition.fields();
        while (fields.hasNext()) {
            var field = fields.next();
            var value = field.getValue();
            boolean pass = switch (field.getKey()) {
                case "fileNameEquals" -> name.equals(value.asText());
                case "fileNameGlob" -> glob(value.asText()).matcher(name).matches();
                case "fileNameRegex" -> Pattern.compile(value.asText()).matcher(name).matches();
                case "jsonPath","xpath" -> content.matches(field.getKey(),value);
                case "minBytes" -> size >= value.longValue();
                case "maxBytes" -> size <= value.longValue();
                case "not" -> mismatch(value,name,size,content)!=null;
                case "all","any" -> {
                    boolean all = field.getKey().equals("all");
                    boolean result = all;
                    for (var child : value) {
                        if ((mismatch(child,name,size,content)==null)!=all) { result = !all; break; }
                    }
                    yield result;
                }
                default -> false;
            };
            if (!pass) return field.getKey();
        }
        return null;
    }

    private static Pattern glob(String mask) {
        var regex = new StringBuilder("(?s)");
        mask.codePoints().forEach(cp -> regex.append(cp=='*'?".*":cp=='?'?".":Pattern.quote(Character.toString(cp))));
        return Pattern.compile(regex.toString());
    }

    public static void validate(JsonNode node,String path,List<String> errors,int depth) {
        if (!node.isObject() || depth>12) { errors.add(path+": expected object, maximum depth 12"); return; }
        node.fields().forEachRemaining(field -> {
            String key = field.getKey(), at = path+"."+key;
            var value = field.getValue();
            switch (key) {
                case "fileNameEquals","fileNameGlob","fileNameRegex" -> {
                    if (!value.isTextual() || value.asText().isBlank()) errors.add(at+": nonempty filename required");
                    else if (!key.equals("fileNameEquals") && value.asText().length()>512) errors.add(at+": maximum length 512");
                    else if (key.equals("fileNameRegex")) {
                        try { Pattern.compile(value.asText()); }
                        catch (com.google.re2j.PatternSyntaxException ex) { errors.add(at+": invalid RE2 expression"); }
                    }
                }
                case "jsonPath","xpath" -> {
                    if (!RuleContent.valid(key,value)) errors.add(at+": expected supported path and textual equals");
                }
                case "minBytes","maxBytes" -> {
                    if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue()<0) errors.add(at+": nonnegative integer required");
                }
                case "not" -> validate(value,at,errors,depth+1);
                case "any","all" -> {
                    if (!value.isArray() || value.isEmpty()) errors.add(at+": nonempty array required");
                    else for (int i=0;i<value.size();i++) validate(value.get(i),at+"["+i+"]",errors,depth+1);
                }
                default -> errors.add(at+": unknown condition");
            }
        });
        if (node.has("minBytes") && node.has("maxBytes") && node.path("minBytes").asLong()>node.path("maxBytes").asLong())
            errors.add(path+": minBytes exceeds maxBytes");
    }
}
