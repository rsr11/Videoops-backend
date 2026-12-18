
package videoops_api.storage;

import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile("local")
@RequestMapping("/api/v1/storage/dev")
public class S3UploadController {

    private final S3UploadService uploadService;
    private final S3MetadataService metadataService;

    public S3UploadController(
            S3UploadService uploadService,
            S3MetadataService metadataService
    ) {
        this.uploadService = uploadService;
        this.metadataService = metadataService;
    }

    @PostMapping("/upload-url")
    public UploadUrlResponse generateUploadUrl() {
        return uploadService.createUploadUrl();
    }

    @GetMapping("/metadata")
    public S3ObjectMetadata getMetadata(
            @RequestParam String objectKey
    ) {
        return metadataService.getMetadata(objectKey);
    }
}
