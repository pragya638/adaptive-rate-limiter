package com.example.ratelimiter.demo;

import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/gateway/demo-scenes")
public class GatewayDemoSceneController {

    private final GatewayDemoSceneService service;

    public GatewayDemoSceneController(GatewayDemoSceneService service) {
        this.service = service;
    }

    @GetMapping
    public GatewayDemoSceneService.SceneStatus status() {
        return service.status();
    }

    @PostMapping("/start")
    public GatewayDemoSceneService.SceneStatus start(@RequestBody Map<String, Object> body) {
        String name = body == null ? null : String.valueOf(body.get("scene"));
        GatewayDemoSceneService.Scene scene;
        try {
            scene = name == null ? null : GatewayDemoSceneService.Scene.valueOf(name.trim().toUpperCase());
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown demo scene.");
        }
        Object rawTargetId = body == null ? null : body.get("targetId");
        long targetId;
        try {
            targetId = rawTargetId == null ? 2L : Long.parseLong(String.valueOf(rawTargetId));
        } catch (NumberFormatException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid target id.");
        }
        return service.start(scene, targetId);
    }

    @PostMapping("/stop")
    public GatewayDemoSceneService.SceneStatus stop() {
        return service.stop();
    }
}
