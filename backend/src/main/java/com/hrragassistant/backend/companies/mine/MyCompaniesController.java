package com.hrragassistant.backend.companies.mine;

import java.util.List;
import java.util.Map;

import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** The companies of the signed-in person's own uploaded reports. */
@RestController
@RequestMapping("/api/companies/mine")
public class MyCompaniesController {

    private final MyCompaniesService service;

    public MyCompaniesController(MyCompaniesService service) {
        this.service = service;
    }

    public record LinkRequest(String lei) {
    }

    @GetMapping
    public List<MyCompaniesService.MyCompanySummary> list(Authentication auth) {
        return service.list(auth.getName());
    }

    @GetMapping("/{key}")
    public MyCompaniesService.MyCompanyView get(@PathVariable String key, Authentication auth) {
        return service.get(auth.getName(), key);
    }

    @PostMapping("/{key}/filings")
    public MyCompaniesService.MyCompanyView link(@PathVariable String key, @RequestBody LinkRequest body, Authentication auth) {
        boolean admin = auth.getAuthorities().stream().anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
        return service.linkFilings(auth.getName(), admin, key, body == null ? null : body.lei());
    }

    @DeleteMapping("/{key}/filings")
    public MyCompaniesService.MyCompanyView unlink(@PathVariable String key, Authentication auth) {
        return service.unlinkFilings(auth.getName(), key);
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, String>> error(ResponseStatusException e) {
        return ResponseEntity.status(e.getStatusCode()).body(Map.of("message", e.getReason() == null ? "Something went wrong" : e.getReason()));
    }
}
