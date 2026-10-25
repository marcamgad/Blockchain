package com.hybrid.blockchain.api;

import com.hybrid.blockchain.AccountState;
import com.hybrid.blockchain.lifecycle.SensorReadings;
import com.hybrid.blockchain.security.JwtAuthFilter;
import com.hybrid.blockchain.security.SecurityConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The contract-visible value of a device (what a contract reads), exposed for verification. Found
 * by the IoT lab run of 2026-10-25: nothing outside the node could check that an older reading did
 * not overwrite a newer one (HC-097), only that it was included.
 */
@SpringBootTest(classes = {IoTRestAPI.class, SecurityConfig.class, JwtAuthFilter.class, MDCCorrelationInterceptor.class})
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_CLASS)   // IoTRestAPI copies the static node at construction
class DeviceReadingEndpointTest {

    static {
        AccountState state = new AccountState();
        state.recordReading(SensorReadings.sensorId("dev-r"), 21_500L, 1_000L);
        state.recordReading(SensorReadings.sensorId("dev-r"), 99_900L, 500L);   // older: refused
        com.hybrid.blockchain.Blockchain b = org.mockito.Mockito.mock(com.hybrid.blockchain.Blockchain.class);
        org.mockito.Mockito.when(b.getState()).thenReturn(state);
        org.mockito.Mockito.when(b.getMempool()).thenReturn(org.mockito.Mockito.mock(com.hybrid.blockchain.Mempool.class));
        org.mockito.Mockito.when(b.getStorage()).thenReturn(org.mockito.Mockito.mock(com.hybrid.blockchain.Storage.class));
        IoTRestAPI.setNode(b, null, null);
    }

    @Autowired
    private MockMvc mvc;

    @Test
    @DisplayName("GET /devices/{id}/reading returns the contract-visible value and its reading time; none -> 404")
    void latestReading() throws Exception {
        mvc.perform(get("/api/v1/devices/dev-r/reading")).andExpect(status().isOk())
                .andExpect(jsonPath("$.deviceId").value("dev-r"))
                .andExpect(jsonPath("$.milliValue").value(21_500))
                .andExpect(jsonPath("$.readingTime").value(1_000));
        mvc.perform(get("/api/v1/devices/never-seen/reading")).andExpect(status().isNotFound());
    }
}
