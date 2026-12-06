package videoops_api.job;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class CloudJobQueryControllerTest {
    private CloudJobQueryService service;
    private MockMvc mvc;
    @BeforeEach void setup() {
        service = mock(CloudJobQueryService.class);
        mvc = MockMvcBuilders.standaloneSetup(new CloudJobQueryController(service,"127.0.0.1")).build();
    }
    @Test void refusesPublicBinding() {
        assertThrows(IllegalStateException.class, () -> new CloudJobQueryController(service,"0.0.0.0"));
    }
    @Test void listDefaultsAndNoStore() throws Exception {
        when(service.listJobs(null,0,10)).thenReturn(new CloudJobQueryService.JobPage(List.of(),0,10,false));
        mvc.perform(get("/api/v1/jobs/cloud").accept(MediaType.APPLICATION_JSON))
            .andExpect(status().isOk()).andExpect(header().string(HttpHeaders.CACHE_CONTROL,"no-store"));
        verify(service).listJobs(null,0,10);
    }
    @Test void invalidStatusReturns400() throws Exception {
        mvc.perform(get("/api/v1/jobs/cloud").param("status","UNKNOWN"))
            .andExpect(status().isBadRequest());
        verifyNoInteractions(service);
    }
    @Test void invalidUuidReturns400() throws Exception {
        mvc.perform(get("/api/v1/jobs/cloud/not-a-uuid"))
            .andExpect(status().isBadRequest());
        verifyNoInteractions(service);
    }
}
