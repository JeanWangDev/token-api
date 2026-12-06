package com.token.api.chat;

import com.token.api.auth.LoginUser;
import com.token.api.common.ApiResponse;
import jakarta.validation.constraints.NotBlank;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

/** 控制台对话接口：会话 CRUD + SSE 流式发送。 */
@RestController
@RequestMapping("/api/chat")
public class ChatController {

  private final ChatService service;

  public ChatController(ChatService service) {
    this.service = service;
  }

  public record CreateRequest(String title, @NotBlank(message = "请选择模型") String model) {}

  public record RenameRequest(@NotBlank(message = "标题不能为空") String title) {}

  @GetMapping("/conversations")
  public ApiResponse<Map<String, Object>> conversations(@AuthenticationPrincipal LoginUser user) {
    List<Map<String, Object>> items = service.conversations(user.id());
    return ApiResponse.ok(Map.of("items", items));
  }

  @PostMapping("/conversations")
  public ApiResponse<Map<String, Object>> create(@AuthenticationPrincipal LoginUser user,
                                                 @RequestBody CreateRequest req) {
    long id = service.create(user.id(), req.title(), req.model());
    return ApiResponse.ok(Map.of("id", id));
  }

  @PatchMapping("/conversations/{id}")
  public ApiResponse<Map<String, Object>> rename(@AuthenticationPrincipal LoginUser user,
                                                 @PathVariable long id,
                                                 @RequestBody RenameRequest req) {
    service.rename(user.id(), id, req.title());
    return ApiResponse.ok(Map.of("ok", true));
  }

  @DeleteMapping("/conversations/{id}")
  public ApiResponse<Map<String, Object>> delete(@AuthenticationPrincipal LoginUser user,
                                                 @PathVariable long id) {
    service.delete(user.id(), id);
    return ApiResponse.ok(Map.of("ok", true));
  }

  @GetMapping("/conversations/{id}/messages")
  public ApiResponse<Map<String, Object>> messages(@AuthenticationPrincipal LoginUser user,
                                                   @PathVariable long id) {
    return ApiResponse.ok(Map.of("items", service.messages(user.id(), id)));
  }

  @PostMapping("/conversations/{id}/messages")
  public ResponseEntity<StreamingResponseBody> send(@AuthenticationPrincipal LoginUser user,
                                                    @PathVariable long id,
                                                    @RequestBody ChatService.StreamRequest req) {
    StreamingResponseBody body = service.send(user.id(), id, req);
    return ResponseEntity.ok()
        .contentType(MediaType.parseMediaType("text/event-stream;charset=UTF-8"))
        .header(HttpHeaders.CACHE_CONTROL, "no-cache")
        .header("X-Accel-Buffering", "no")
        .body(body);
  }
}
