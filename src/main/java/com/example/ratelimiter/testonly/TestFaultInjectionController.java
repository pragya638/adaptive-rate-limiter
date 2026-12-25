package com.example.ratelimiter.testonly;

import java.util.Map;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("test-faults")
@ConditionalOnProperty(name = "test-fault-injection.enabled", havingValue = "true")
@RequestMapping(path = "/test/fault-injection", produces = MediaType.APPLICATION_JSON_VALUE)
public class TestFaultInjectionController {

    private final TestFaultInjectionService faultInjectionService;

    public TestFaultInjectionController(TestFaultInjectionService faultInjectionService) {
        this.faultInjectionService = faultInjectionService;
    }

    public record ArmResponse(String status) {
    }

    @PostMapping(path = "/arm")
    public ArmResponse arm(@RequestParam(name = "mode") String mode) {
        if (mode == null || mode.isBlank()) {
            throw new IllegalArgumentException("mode is required");
        }
        TestFaultInjectionService.Mode parsed = TestFaultInjectionService.Mode.valueOf(
                mode.trim().toUpperCase());
        faultInjectionService.arm(parsed);
        return new ArmResponse(faultInjectionService.status());
    }

    @PostMapping(path = "/disarm")
    public ArmResponse disarm() {
        faultInjectionService.disarm();
        return new ArmResponse(faultInjectionService.status());
    }

    @GetMapping(path = "/status")
    public Map<String, String> status() {
        return Map.of("armed", faultInjectionService.status());
    }
}
