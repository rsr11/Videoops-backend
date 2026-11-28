
package videoops_api.storage;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.*;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class S3MetadataServiceTest {

    private S3Client s3Client;
    private S3MetadataService metadataService;

    private static final String BUCKET =
            "videoops-test-bucket";

    private static final String OBJECT_KEY =
            "uploads/08f140e6-2bb8-4521-b9b4-e7b99abe5c16.mp4";

    @BeforeEach
    void setUp() {
        s3Client = mock(S3Client.class);

        metadataService = new S3MetadataService(
                s3Client,
                BUCKET
        );
    }

    @Test
    void shouldReturnUploadedVideoMetadata() {

        Instant modified = Instant.parse(
                "2026-11-26T16:30:00Z"
        );

        HeadObjectResponse response =
                HeadObjectResponse.builder()
                        .contentLength(16568227L)
                        .contentType("video/mp4")
                        .eTag("\"test-etag\"")
                        .lastModified(modified)
                        .build();

        when(s3Client.headObject(
                any(HeadObjectRequest.class)
        )).thenReturn(response);

        S3ObjectMetadata result =
                metadataService.getMetadata(OBJECT_KEY);

        assertEquals(
                OBJECT_KEY,
                result.objectKey()
        );

        assertEquals(
                16568227L,
                result.sizeBytes()
        );

        assertEquals(
                "video/mp4",
                result.contentType()
        );

        assertEquals(
                "\"test-etag\"",
                result.eTag()
        );

        assertEquals(
                modified,
                result.lastModified()
        );

        verify(s3Client, times(1))
                .headObject(any(HeadObjectRequest.class));
    }

    @Test
    void shouldRejectInvalidObjectKey() {

        ResponseStatusException exception =
                assertThrows(
                    ResponseStatusException.class,
                    () -> metadataService.getMetadata(
                        "private/secret.mp4"
                    )
                );

        assertEquals(
                HttpStatus.BAD_REQUEST,
                exception.getStatusCode()
        );

        verifyNoInteractions(s3Client);
    }

    @Test
    void shouldReturn404WhenVideoDoesNotExist() {

        S3Exception exception =
                (S3Exception) S3Exception.builder()
                    .statusCode(404)
                    .message("Not Found")
                    .build();

        when(s3Client.headObject(
                any(HeadObjectRequest.class)
        )).thenThrow(exception);

        ResponseStatusException result =
                assertThrows(
                    ResponseStatusException.class,
                    () -> metadataService.getMetadata(
                        OBJECT_KEY
                    )
                );

        assertEquals(
                HttpStatus.NOT_FOUND,
                result.getStatusCode()
        );
    }
}
