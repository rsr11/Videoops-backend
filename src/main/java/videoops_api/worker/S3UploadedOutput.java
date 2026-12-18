
package videoops_api.worker;

public record S3UploadedOutput(
    String bucket,
    String objectKey,
    long sizeBytes,
    String eTag
) {}
