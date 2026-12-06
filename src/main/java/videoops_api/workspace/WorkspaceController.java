package videoops_api.workspace;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import videoops_api.job.JobStatus;
import videoops_api.job.VideoJob;
import videoops_api.video.VideoPreset;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/workspace")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = {"videoops.auth.enabled", "videoops.ownership.enabled"}, havingValue = "true")
public class WorkspaceController {
    private final OwnedStorageService storage;
    private final OwnedJobCreationService creation;
    private final OwnedJobQueryService query;
    public WorkspaceController(OwnedStorageService storage, OwnedJobCreationService creation, OwnedJobQueryService query) {
        this.storage=storage; this.creation=creation; this.query=query;
    }
    private UUID owner(Jwt jwt) { return UUID.fromString(jwt.getSubject()); }

    @PostMapping("/uploads")
    public ResponseEntity<OwnedStorageService.UploadResponse> upload(@AuthenticationPrincipal Jwt jwt,
            @Valid @RequestBody UploadRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore())
            .body(storage.createUpload(owner(jwt), request.sizeBytes()));
    }
    @PostMapping("/jobs")
    public ResponseEntity<VideoJob> create(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody CreateJobRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore())
            .body(creation.create(owner(jwt),request.objectKey(),request.preset()));
    }
    @GetMapping("/jobs")
    public ResponseEntity<OwnedJobQueryService.JobPage> list(@AuthenticationPrincipal Jwt jwt,
            @RequestParam(name="status",required=false) JobStatus status,
            @RequestParam(name="page",defaultValue="0") int page,
            @RequestParam(name="size",defaultValue="10") int size) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(query.listJobs(owner(jwt),status,page,size));
    }
    @GetMapping("/jobs/{jobId}")
    public ResponseEntity<OwnedJobQueryService.CloudJobResponse> get(@AuthenticationPrincipal Jwt jwt,
            @PathVariable("jobId") UUID jobId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(query.getJob(owner(jwt),jobId));
    }
    @GetMapping("/jobs/{jobId}/download-url")
    public ResponseEntity<OwnedStorageService.DownloadResponse> download(@AuthenticationPrincipal Jwt jwt,
            @PathVariable("jobId") UUID jobId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(storage.download(owner(jwt),jobId));
    }
    public record UploadRequest(@NotNull @Min(1) @Max(OwnedStorageService.MAX_BYTES) Long sizeBytes) {}
    public record CreateJobRequest(@NotBlank @Size(max=512) String objectKey, @NotNull VideoPreset preset) {}
}
