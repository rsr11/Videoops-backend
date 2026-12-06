
package videoops_api.storage;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@Profile("local & !worker")
@ConditionalOnProperty(
    name = "videoops.storage.download.enabled",
    havingValue = "true"
)
@RequestMapping("/api/v1/storage/dev/jobs")
public class S3DownloadController {

    private final S3DownloadService downloadService;

    public S3DownloadController(
            S3DownloadService downloadService,
            @Value("${server.address:}") String serverAddress
    ) {
        if (!"127.0.0.1".equals(serverAddress)) {
            throw new IllegalStateException(
                "Development download API requires " +
                "server.address=127.0.0.1"
            );
        }

        this.downloadService = downloadService;
    }

    @GetMapping("/{jobId}/download-url")
    public ResponseEntity<S3DownloadService.DownloadUrlResponse>
            generateDownloadUrl(
                @PathVariable("jobId") UUID jobId
            ) {

        return ResponseEntity.ok()
            .cacheControl(CacheControl.noStore())
            .body(
                downloadService.createDownloadUrl(jobId)
            );
    }
}
