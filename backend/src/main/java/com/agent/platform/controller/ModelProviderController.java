package com.agent.platform.controller;

import com.agent.platform.common.Result;
import com.agent.platform.security.SecurityUtils;
import com.agent.platform.service.ModelProviderService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/providers")
public class ModelProviderController {

    private final ModelProviderService providerService;

    public ModelProviderController(ModelProviderService providerService) {
        this.providerService = providerService;
    }

    @GetMapping
    public Result<List<ModelProviderService.ProviderVO>> list() {
        return Result.ok(providerService.listForUser(SecurityUtils.currentUserId()));
    }

    @GetMapping("/presets")
    public Result<List<Map<String, Object>>> presets() {
        return Result.ok(providerService.presets());
    }

    @PostMapping
    public Result<ModelProviderService.ProviderVO> create(@Valid @RequestBody ModelProviderService.SaveProviderReq req) {
        return Result.ok(providerService.create(SecurityUtils.currentUserId(), req));
    }

    @PutMapping("/{id}")
    public Result<ModelProviderService.ProviderVO> update(@PathVariable Long id,
                                                          @Valid @RequestBody ModelProviderService.SaveProviderReq req) {
        return Result.ok(providerService.update(SecurityUtils.currentUserId(), id, req));
    }

    @PostMapping("/fetch-models")
    public Result<List<String>> fetchModels(@RequestBody Map<String, String> req) {
        return Result.ok(providerService.fetchRemoteModels(req.get("baseUrl"), req.get("apiKey")));
    }

    @PostMapping("/{id}/test")
    public Result<Map<String, Object>> test(@PathVariable Long id) {
        return Result.ok(providerService.testConnectivity(SecurityUtils.currentUserId(), id));
    }

    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable Long id) {
        providerService.delete(SecurityUtils.currentUserId(), id);
        return Result.ok();
    }
}
