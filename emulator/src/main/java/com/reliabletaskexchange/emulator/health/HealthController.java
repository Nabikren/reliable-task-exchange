package com.reliabletaskexchange.emulator.health;

import java.time.Clock;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/health")
public class HealthController {

    static final String SERVICE_NAME = "emulator";

    private final DatabaseProbe databaseProbe;
    private final Clock clock;

    public HealthController(DatabaseProbe databaseProbe, Clock clock) {
        this.databaseProbe = databaseProbe;
        this.clock = clock;
    }

    @GetMapping
    public ResponseEntity<HealthResponse> health() {
        ComponentStatus database = databaseProbe.check();
        HealthResponse body = new HealthResponse(SERVICE_NAME, database, database, clock.instant());
        HttpStatus status = database == ComponentStatus.UP ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE;
        return ResponseEntity.status(status).body(body);
    }
}
