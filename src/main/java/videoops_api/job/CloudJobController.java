
package videoops_api.job;

import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import videoops_api.video.VideoPreset;

@RestController
@Profile("local")
@RequestMapping("/api/v1/jobs/cloud")
public class CloudJobController {

    private final S3JobService s3JobService;

    public CloudJobController(
            S3JobService s3JobService
    ) {
        this.s3JobService = s3JobService;
    }

    @PostMapping
    public ResponseEntity<VideoJob> createCloudJob(
            @RequestBody CloudJobRequest request
    ) {
        if (request.objectKey() == null ||
                request.objectKey().isBlank()) {
            throw new org.springframework.web.server.ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "S3 object key is required"
            );
        }

        VideoJob job = s3JobService.createJob(
            request.objectKey(),
            request.preset()
        );

        return ResponseEntity
                .status(HttpStatus.CREATED)
                .body(job);
    }

    public record CloudJobRequest(
            String objectKey,
            VideoPreset preset
    ) {}
}
