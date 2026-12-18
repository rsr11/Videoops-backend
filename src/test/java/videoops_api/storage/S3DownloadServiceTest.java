
package videoops_api.storage;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.web.server.ResponseStatusException;

import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;
import software.amazon.awssdk.services.s3.presigner.model.PresignedGetObjectRequest;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class S3DownloadServiceTest {

    private static final String BUCKET =
            "videoops-test-bucket";

    private static final UUID JOB_ID =
            UUID.randomUUID();

    private static final String OUTPUT_KEY =
            "outputs/" + JOB_ID + "/" +
            UUID.randomUUID() + "/vertical.mp4";

    private JdbcTemplate jdbc;
    private S3Presigner presigner;
    private S3DownloadService service;

    @BeforeEach
    void setUp() {
        jdbc = mock(JdbcTemplate.class);
        presigner = mock(S3Presigner.class);

        service = new S3DownloadService(
            jdbc,
            presigner,
            BUCKET
        );
    }

    private void mockRows(
            List<S3DownloadService.OutputRow> rows
    ) {
        when(jdbc.query(
            anyString(),
            ArgumentMatchers
                .<RowMapper<S3DownloadService.OutputRow>>any(),
            eq(JOB_ID)
        )).thenReturn(rows);
    }

    @Test
    void shouldGenerateDownloadUrlForCompletedJob()
            throws Exception {

        mockRows(List.of(
            new S3DownloadService.OutputRow(
                "COMPLETED",
                BUCKET,
                OUTPUT_KEY,
                5910719L
            )
        ));

        var signed = mock(
            PresignedGetObjectRequest.class
        );

        Instant expiry =
                Instant.now().plusSeconds(300);

        when(signed.url()).thenReturn(
            URI.create(
                "https://example.com/signed-video.mp4"
            ).toURL()
        );

        when(signed.expiration()).thenReturn(expiry);

        when(presigner.presignGetObject(
            any(GetObjectPresignRequest.class)
        )).thenReturn(signed);

        var response = service.createDownloadUrl(JOB_ID);

        assertEquals(JOB_ID, response.jobId());
        assertEquals(5910719L, response.sizeBytes());
        assertEquals(expiry, response.expiresAt());

        assertEquals(
            "https://example.com/signed-video.mp4",
            response.downloadUrl()
        );

        var captor = ArgumentCaptor.forClass(
            GetObjectPresignRequest.class
        );

        verify(presigner).presignGetObject(
            captor.capture()
        );

        var request = captor.getValue();

        assertEquals(
            Duration.ofMinutes(5),
            request.signatureDuration()
        );

        assertEquals(
            BUCKET,
            request.getObjectRequest().bucket()
        );

        assertEquals(
            OUTPUT_KEY,
            request.getObjectRequest().key()
        );

        assertEquals(
            "video/mp4",
            request.getObjectRequest().responseContentType()
        );
    }

    @Test
    void shouldRejectUnknownJob() {

        mockRows(List.of());

        var error = assertThrows(
            ResponseStatusException.class,
            () -> service.createDownloadUrl(JOB_ID)
        );

        assertEquals(
            HttpStatus.NOT_FOUND,
            error.getStatusCode()
        );

        verifyNoInteractions(presigner);
    }

    @Test
    void shouldRejectPendingJob() {

        mockRows(List.of(
            new S3DownloadService.OutputRow(
                "PENDING", null, null, 0
            )
        ));

        var error = assertThrows(
            ResponseStatusException.class,
            () -> service.createDownloadUrl(JOB_ID)
        );

        assertEquals(
            HttpStatus.CONFLICT,
            error.getStatusCode()
        );

        verifyNoInteractions(presigner);
    }

    @Test
    void shouldRejectMissingCloudOutput() {

        mockRows(List.of(
            new S3DownloadService.OutputRow(
                "COMPLETED", BUCKET, null, 0
            )
        ));

        var error = assertThrows(
            ResponseStatusException.class,
            () -> service.createDownloadUrl(JOB_ID)
        );

        assertEquals(
            HttpStatus.CONFLICT,
            error.getStatusCode()
        );

        verifyNoInteractions(presigner);
    }

    @Test
    void shouldRejectUnexpectedBucket() {

        mockRows(List.of(
            new S3DownloadService.OutputRow(
                "COMPLETED",
                "another-bucket",
                OUTPUT_KEY,
                100L
            )
        ));

        assertThrows(
            ResponseStatusException.class,
            () -> service.createDownloadUrl(JOB_ID)
        );

        verifyNoInteractions(presigner);
    }

    @Test
    void shouldRejectOutputFromAnotherJob() {

        String wrongKey =
            "outputs/" + UUID.randomUUID() + "/" +
            UUID.randomUUID() + "/vertical.mp4";

        mockRows(List.of(
            new S3DownloadService.OutputRow(
                "COMPLETED",
                BUCKET,
                wrongKey,
                100L
            )
        ));

        assertThrows(
            ResponseStatusException.class,
            () -> service.createDownloadUrl(JOB_ID)
        );

        verifyNoInteractions(presigner);
    }

    @Test
    void shouldRejectPublicServerBinding() {

        assertThrows(
            IllegalStateException.class,
            () -> new S3DownloadController(
                service,
                "0.0.0.0"
            )
        );
    }
}


