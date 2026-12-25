package com.example.ratelimiter.api;

import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/apis")
public class TrafficRunController {

    private final TrafficRunService service;

    public TrafficRunController(TrafficRunService service) {
        this.service = service;
    }

    @PostMapping("/{targetId}/runs")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public TrafficRunDto start(@PathVariable Long targetId, @RequestBody(required = false) TrafficRunRequest request) {
        return service.start(targetId, request);
    }

    @PostMapping(value = "/{targetId}/runs/dataset/validate", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public DatasetValidationResponse validateDataset(@PathVariable Long targetId, @RequestPart("file") MultipartFile file) {
        return service.validateDataset(targetId, file);
    }

    @PostMapping(value = "/{targetId}/runs/dataset", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.ACCEPTED)
    public TrafficRunDto startDataset(@PathVariable Long targetId,
            @RequestPart("file") MultipartFile file,
            @RequestParam(name = "concurrency", required = false) Integer concurrency,
            @RequestParam(name = "maxDurationSeconds", required = false) Integer maxDurationSeconds) {
        return service.startDataset(targetId, file, new DatasetReplayStartRequest(concurrency, maxDurationSeconds));
    }

    @PostMapping("/runs/{runId}/stop")
    public TrafficRunDto stop(@PathVariable String runId) {
        return service.cancel(runId);
    }

    @GetMapping("/runs/{runId}")
    public TrafficRunDto get(@PathVariable String runId) {
        return service.get(runId);
    }

    @GetMapping("/{targetId}/runs")
    public List<TrafficRunDto> list(@PathVariable Long targetId) {
        return service.listForTarget(targetId);
    }
}
