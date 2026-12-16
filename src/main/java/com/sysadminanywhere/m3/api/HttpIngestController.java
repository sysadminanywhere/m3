package com.sysadminanywhere.m3.api;

import com.sysadminanywhere.m3.runtime.DirectoryIngestScheduler;
import java.io.InputStream;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v2")
public class HttpIngestController {
    private final DirectoryIngestScheduler ingest;
    private final long limit;

    public HttpIngestController(DirectoryIngestScheduler ingest,@Value("${m3.ingest.http-max-bytes:67108864}") long limit) {
        if (limit<1) throw new IllegalArgumentException("Positive HTTP input limit required");
        this.ingest=ingest;
        this.limit=limit;
    }

    @PostMapping(value="/ingest",consumes="application/octet-stream")
    public ResponseEntity<?> receive(@RequestParam String source,@RequestParam String name,InputStream body) {
        if (source.isBlank() || name.isBlank() || name.equals(".") || name.equals("..")
                || name.getBytes(java.nio.charset.StandardCharsets.UTF_8).length>210
                || name.chars().anyMatch(c -> Character.isISOControl(c) || "/\\:*?<>|\"".indexOf(c)>=0))
            return ResponseEntity.badRequest().body(Map.of("error","invalid_source_or_name"));
        String checksum=ingest.receive(source,name,body,limit);
        if (checksum==null) return ResponseEntity.status(409).body(Map.of("error","configuration_changed"));
        return ResponseEntity.accepted().body(Map.of("source",source,"checksum",checksum));
    }
}
