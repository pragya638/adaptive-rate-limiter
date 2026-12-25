package com.example.ratelimiter.api;

import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Management API for target API registrations.
 *
 * <p>These routes are excluded from the inbound demo rate limiter: they are the
 * platform's own control plane, not traffic being rate limited.
 */
@RestController
@RequestMapping("/api/apis")
public class ApiTargetController {

    private final ApiTargetService service;

    public ApiTargetController(ApiTargetService service) {
        this.service = service;
    }

    @GetMapping
    public List<ApiTargetDto> list() {
        return service.list();
    }

    @GetMapping("/{id}")
    public ApiTargetDto get(@PathVariable Long id) {
        return service.get(id);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ApiTargetDto create(@RequestBody ApiTargetRequest request) {
        return service.create(request);
    }

    @PutMapping("/{id}")
    public ApiTargetDto update(@PathVariable Long id, @RequestBody ApiTargetRequest request) {
        return service.update(id, request);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable Long id) {
        service.delete(id);
    }

    @PostMapping("/{id}/test")
    public ApiTestResultDto test(@PathVariable Long id) {
        return service.test(id);
    }

    @PostMapping("/test")
    public ApiTestResultDto testAdhoc(@RequestBody ApiTestRequest request) {
        return service.testAdhoc(request);
    }
}
