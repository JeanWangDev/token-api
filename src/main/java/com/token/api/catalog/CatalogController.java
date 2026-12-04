package com.token.api.catalog;

import com.token.api.common.ApiResponse;
import com.token.api.model.Dtos.GroupRow;
import com.token.api.model.Dtos.ModelRow;
import com.token.api.repo.CatalogRepo;
import com.token.api.repo.UsageRepo;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/catalog")
public class CatalogController {

  private final CatalogRepo catalog;
  private final UsageRepo usage;

  public CatalogController(CatalogRepo catalog, UsageRepo usage) {
    this.catalog = catalog;
    this.usage = usage;
  }

  @GetMapping("/groups")
  public ApiResponse<Map<String, Object>> groups() {
    List<GroupRow> rows = catalog.listGroups();
    return ApiResponse.ok(Map.of("items", rows));
  }

  @GetMapping("/models")
  public ApiResponse<Map<String, Object>> models(
      @RequestParam(required = false) Long group,
      @RequestParam(required = false) String vendor,
      @RequestParam(required = false) String q) {
    List<ModelRow> rows = catalog.listModels(group);
    if (vendor != null && !vendor.isBlank() && !"all".equals(vendor)) {
      rows = rows.stream().filter(m -> m.vendor().equalsIgnoreCase(vendor)).toList();
    }
    if (q != null && !q.isBlank()) {
      String keyword = q.trim().toLowerCase();
      rows = rows.stream()
          .filter(m -> m.name().toLowerCase().contains(keyword)
              || String.valueOf(m.vendor()).toLowerCase().contains(keyword))
          .toList();
    }
    Map<String, UsageRepo.ModelPerf> perf = new java.util.HashMap<>();
    for (UsageRepo.ModelPerf item : usage.modelPerf()) {
      perf.put(item.model(), item);
    }
    List<Map<String, Object>> enriched = rows.stream().map(m -> {
      Map<String, Object> map = new java.util.LinkedHashMap<>();
      map.put("id", m.id());
      map.put("name", m.name());
      map.put("vendor", m.vendor());
      map.put("groupId", m.groupId());
      map.put("groupName", m.groupName());
      map.put("ratio", m.ratio());
      map.put("inputPrice", m.inputPrice());
      map.put("outputPrice", m.outputPrice());
      map.put("cachePrice", m.cachePrice());
      map.put("contextLimit", m.contextLimit());
      map.put("endpoints", m.endpoints());
      map.put("description", m.description());
      UsageRepo.ModelPerf p = perf.get(m.name());
      map.put("requests", p == null ? 0 : p.requests());
      map.put("avgLatencyMs", p == null ? 0 : p.avgLatencyMs());
      map.put("tokensPerSec", p == null ? 0 : Math.round(p.tokensPerSec() * 10) / 10.0);
      return map;
    }).toList();
    return ApiResponse.ok(Map.of("items", enriched, "vendors", catalog.vendors()));
  }

  @GetMapping("/endpoints")
  public ApiResponse<Map<String, Object>> endpoints() {
    return ApiResponse.ok(Map.of(
        "default", "http://localhost:8080",
        "items", List.of(
            Map.of("name", "OpenAI 兼容", "path", "/v1/chat/completions", "protocol", "openai"),
            Map.of("name", "Anthropic 原生", "path", "/v1/messages", "protocol", "anthropic"),
            Map.of("name", "模型列表", "path", "/v1/models", "protocol", "openai"))));
  }
}
