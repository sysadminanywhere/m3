package com.sysadminanywhere.m3.runtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class RuleEvaluatorTest {
    private final ObjectMapper mapper=new ObjectMapper();

    @Test void priorityThenStableOrderWithNestedConditions() throws Exception {
        var doc=mapper.readTree("""
            {"sources":[{"id":"s","ruleSelection":"FIRST_MATCHING"}],"rules":[
              {"id":"fallback","sourceIds":["s"]},
              {"id":"csv","priority":5,"sourceIds":["s"],"condition":{"all":[
                {"any":[{"fileNameGlob":"data-?.csv"},{"fileNameRegex":"data-[0-9]+[.]csv"}]},
                {"not":{"fileNameEquals":"data-x.csv"}},{"minBytes":5,"maxBytes":9}]}},
              {"id":"same","priority":5,"sourceIds":["s"]}]}
            """);
        for (String file : new String[]{"data-a.csv","data-123.csv"}) {
            var decisions=RuleEvaluator.evaluate(doc,"s",file,5);
            assertEquals("csv",decisions.getFirst().ruleId());
            assertTrue(decisions.getFirst().selected());
            assertEquals("FIRST_MATCHING",decisions.getLast().reason());
        }
        assertFalse(RuleEvaluator.evaluate(doc,"s","data-x.csv",5).getFirst().selected());
        assertFalse(RuleEvaluator.evaluate(doc,"s","data-a.csv",10).getFirst().selected());
        assertFalse(RuleEvaluator.evaluate(doc,"s","data-aXcsv",6).getFirst().selected());
    }

    @Test void contentSelectorsUseExactValuesAndRejectExternalEntities() throws Exception {
        var doc=mapper.readTree("""
              {"rules":[{"id":"json","sourceIds":["s"],"condition":{"jsonPath":{"path":"$.items[0].sku","equals":"A"}}},
                        {"id":"xml","sourceIds":["s"],"condition":{"xpath":{"path":"/order/@sku","equals":"A"}}}]}
              """);
        var json=mapper.writeValueAsBytes(java.util.Map.of("items",java.util.List.of(java.util.Map.of("sku","A"))));
        assertTrue(RuleEvaluator.evaluate(doc,"s","a",json.length,json).getFirst().selected());
        byte[] xml="<order sku='A'/>".getBytes();
        assertTrue(RuleEvaluator.evaluate(doc,"s","a",xml.length,xml).getLast().selected());
        byte[] invalid="<!DOCTYPE order><order sku='A'/>".getBytes();
        assertEquals("CONTENT_UNAVAILABLE",RuleEvaluator.evaluate(doc,"s","a",invalid.length,invalid).getLast().reason());
        var errors=new ArrayList<String>();
        for (var rule:doc.path("rules")) RuleEvaluator.validate(rule.path("condition"),"condition",errors,0);
        assertTrue(errors.isEmpty(),errors.toString());
    }

    @Test void refusesInvalidExpressionsAndBounds() throws Exception {
        var errors=new ArrayList<String>();
        RuleEvaluator.validate(mapper.readTree("""
            {"fileNameRegex":"[","minBytes":10,"maxBytes":1,"any":[],"unexpected":true}
            """),"condition",errors,0);
        assertEquals(4,errors.size());
    }
}
