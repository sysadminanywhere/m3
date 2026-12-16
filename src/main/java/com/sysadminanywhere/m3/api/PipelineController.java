package com.sysadminanywhere.m3.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.sysadminanywhere.m3.runtime.MessagePipeline;
import java.util.ArrayList;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v2/configuration")
public class PipelineController {
    private final MessagePipeline pipeline;
    public PipelineController(MessagePipeline pipeline) { this.pipeline=pipeline; }

    public record Example(byte[] sample,JsonNode pipeline) {}

    @PostMapping("/preview-pipeline")
    public ResponseEntity<?> preview(@RequestBody Example request) {
        if (request.sample()==null || request.sample().length>MessagePipeline.LIMIT || request.pipeline()==null)
            return ResponseEntity.badRequest().body(Map.of("error","invalid_sample"));
        var errors=new ArrayList<String>();
        MessagePipeline.validate(request.pipeline(),"pipeline",errors);
        if (!errors.isEmpty()) return ResponseEntity.badRequest().body(Map.of("errors",errors));
        try {
            var output=pipeline.apply(request.sample(),request.pipeline());
            return ResponseEntity.ok(Map.of("size",output.length,"result",output));
        } catch (java.io.IOException failure) {
            return ResponseEntity.unprocessableContent().body(Map.of("error",failure.getMessage()));
        }
    }
}
