package org.example.voice.analysis.controller;

import lombok.RequiredArgsConstructor;
import org.example.voice.analysis.application.NewsDirectService;
import org.example.voice.analysis.infrastructure.runpod.RunPodContractException;
import org.example.voice.common.response.ApiResponse;
import org.example.voice.common.security.LoginUser;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/training-sessions/{sessionId}/news-direct")
public class NewsDirectController {
    private final NewsDirectService service;
    public record Reservation(long recordingId, Boolean accepted, String policyRevision) {}

    @PostMapping
    public ResponseEntity<ApiResponse<NewsDirectService.Grant>> reserve(@AuthenticationPrincipal LoginUser user,
            @PathVariable long sessionId, @RequestBody Reservation body) {
        if (user == null) throw new RunPodContractException(401, "UNAUTHORIZED");
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(
                ApiResponse.success("문장 분석 접수 정보", service.reserve(user.id(), sessionId,
                        body.recordingId(), Boolean.TRUE.equals(body.accepted()), body.policyRevision())));
    }

    @GetMapping
    public ResponseEntity<ApiResponse<NewsDirectService.Status>> status(@AuthenticationPrincipal LoginUser user,
            @PathVariable long sessionId) {
        if (user == null) throw new RunPodContractException(401, "UNAUTHORIZED");
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(
                ApiResponse.success("문장 분석 저장 상태", service.status(user.id(), sessionId)));
    }
}
