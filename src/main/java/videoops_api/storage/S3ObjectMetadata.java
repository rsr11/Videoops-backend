
package videoops_api.storage;

import java.time.Instant;

public record S3ObjectMetadata(
        String objectKey,
        long sizeBytes,
        String contentType,
        String eTag,
        Instant lastModified
) {}
