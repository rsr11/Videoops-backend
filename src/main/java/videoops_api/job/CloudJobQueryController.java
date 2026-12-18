package videoops_api.job;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@Profile("local & !worker")
@ConditionalOnProperty(name = "videoops.jobs.query.enabled", havingValue = "true")
@RequestMapping("/api/v1/jobs/cloud")
public class CloudJobQueryController {
    private final CloudJobQueryService service;

    public CloudJobQueryController(CloudJobQueryService service,
            @Value("${server.address:}") String serverAddress) {
        if (!"127.0.0.1".equals(serverAddress)) {
            throw new IllegalStateException("Development cloud query API requires server.address=127.0.0.1");
        }
        this.service = service;
    }

    @GetMapping("/{jobId}")
    public ResponseEntity<CloudJobQueryService.CloudJobResponse> getJob(
            @PathVariable("jobId") UUID jobId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.getJob(jobId));
    }

    @GetMapping
    public ResponseEntity<CloudJobQueryService.JobPage> listJobs(
            @RequestParam(name = "status", required = false) JobStatus status,
            @RequestParam(name = "page", defaultValue = "0") int page,
            @RequestParam(name = "size", defaultValue = "10") int size) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.listJobs(status, page, size));
    }
}
